package com.untold.backend.question;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.hibernate.Hibernate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.untold.backend.cases.Case;
import com.untold.backend.cases.Keyword;
import com.untold.backend.cases.KeywordRepository;
import com.untold.backend.common.exception.ResourceNotFoundException;
import com.untold.backend.question.dto.QuestionAnswerResponse;
import com.untold.backend.session.GameSession;
import com.untold.backend.session.GameSessionRepository;
import com.untold.backend.session.SessionKeyword;
import com.untold.backend.session.SessionKeywordRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class QuestionService {
	private final QuestionRepository questionRepository;
	private final GameSessionRepository gameSessionRepository;
	private final KeywordRepository keywordRepository;
    private final SessionKeywordRepository sessionKeywordRepository;
	private final AnswerService answerService;
	private final TransactionTemplate transactionTemplate;
	
	public QuestionAnswerResponse ask(UUID sessionId, String questionText) {
		Case gameCase = transactionTemplate.execute(status ->
				(Case) Hibernate.unproxy(findSession(sessionId).getGameCase()));
		List<String> keywordTexts = keywordRepository.findByGameCase_Id(gameCase.getId()).stream()
				.map(Keyword::getKeywordText)
				.collect(Collectors.toList());
		
		LlmAnswer llmAnswer = answerService.ask(
				gameCase.getPremise(),
				gameCase.getFullTruth(), 
				questionText, 
				keywordTexts,
				gameCase.getJudgmentNotes()
		);
		
		return transactionTemplate.execute(status -> saveAnswer(sessionId, questionText, llmAnswer));
	}
	
	private GameSession findSession(UUID sessionId) {
		return gameSessionRepository.findById(sessionId)
				.orElseThrow(() -> new ResourceNotFoundException("세션을 찾을 수 없습니다."));
	}
	
	private QuestionAnswerResponse saveAnswer(UUID sessionId, String questionText, LlmAnswer llmAnswer) {
		GameSession session = findSession(sessionId);
		List<Keyword> allKeywords = keywordRepository.findByGameCase_Id(session.getGameCase().getId());
		
		Question question = new Question();
		question.setGameSession(session);
		question.setQuestionText(questionText);
		question.setAiAnswer(llmAnswer.getAnswer());
		questionRepository.save(question);
		
		session.setQuestionCount(session.getQuestionCount() + 1);
		
		if(session.getQuestionCount() == 10 && session.getHintsRevealed() < 1) {
			session.setHintsRevealed(1);
		}else if(session.getQuestionCount() == 20 && session.getHintsRevealed() < 2) {
			session.setHintsRevealed(2);
		}
		
		for (String matchedKeywordText : llmAnswer.getMatchedKeywords()) {
	        allKeywords.stream()
	                .filter(k -> k.getKeywordText().equals(matchedKeywordText))
	                .findFirst()
	                .ifPresent(keyword -> {
	                    boolean alreadyUnlocked = sessionKeywordRepository
	                            .existsByGameSession_IdAndKeyword_Id(sessionId, keyword.getId());
	                    if (!alreadyUnlocked) {
	                        SessionKeyword sessionKeyword = new SessionKeyword();
	                        sessionKeyword.setGameSession(session);
	                        sessionKeyword.setKeyword(keyword);
	                        sessionKeywordRepository.save(sessionKeyword);
	                    }
	                });
	    }

	    List<String> unlockedKeywords = sessionKeywordRepository.findByGameSession_Id(sessionId).stream()
	            .map(sk -> sk.getKeyword().getKeywordText())
	            .collect(Collectors.toList());
	    boolean isSolved = unlockedKeywords.size() >= allKeywords.size();

	    if (isSolved && !session.isSolved()) {
	        session.setSolved(true);
	        session.setEndedAt(java.time.LocalDateTime.now());
	    }

	    gameSessionRepository.save(session);

	    return new QuestionAnswerResponse(llmAnswer.getAnswer(), unlockedKeywords, isSolved);
	}
}
