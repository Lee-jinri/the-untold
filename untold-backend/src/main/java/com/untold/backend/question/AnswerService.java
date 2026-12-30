package com.untold.backend.question;

import java.util.List;

import org.springframework.stereotype.Service;

import com.untold.backend.question.LlmService.ClaimJudgment;
import com.untold.backend.question.LlmService.Decomposition;
import com.untold.backend.question.LlmService.QuestionType;
import com.untold.backend.question.LlmService.Verdict;

@Service
public class AnswerService {
	private final LlmService llmService;

	public AnswerService(LlmService llmService) {
		this.llmService = llmService;
	}

	public LlmAnswer ask(String premise, String fullTruth, String questionText, List<String> keywords, String judgmentNotes) {
		// 1. 쪼개기
		Decomposition d = llmService.decompose(questionText);

		if (d.type() == QuestionType.OPEN_ENDED)
			return new LlmAnswer("예/아니오로 답할 수 있는 질문으로 다시 물어봐 주세요.", List.of());
		if (d.type() == QuestionType.META)
			return new LlmAnswer("관련 없는 질문입니다", List.of());

		// 2. 명제별 판정
		ClaimJudgment j = llmService.judgeClaims(premise, fullTruth, questionText, d.claims(), keywords, judgmentNotes);

		// 3. 최종 판단
		return new LlmAnswer(combine(j.verdicts()), j.matchedKeywords());
	}

	private String combine(List<Verdict> verdicts) {
		if (verdicts.stream().allMatch(v -> v == Verdict.YES))        return "예";
		if (verdicts.stream().allMatch(v -> v == Verdict.IRRELEVANT)) return "관련 없는 질문입니다";
		// YES가 하나도 없으면(전부 NO, NO+IRRELEVANT) 맞은 사실이 없으므로 "아니오"
		if (verdicts.stream().noneMatch(v -> v == Verdict.YES))       return "아니오";
		return "부분적으로 옳습니다";
	}
}