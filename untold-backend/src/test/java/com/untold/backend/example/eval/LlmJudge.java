package com.untold.backend.example.eval;

import com.untold.backend.question.AnswerService;
import com.untold.backend.question.LlmAnswer;

/** 방식 1: 지금 쓰는 LlmService 그대로 */
public class LlmJudge implements QuestionJudge {

    private final AnswerService answerService;

    public LlmJudge(AnswerService answerService) {
        this.answerService = answerService;
    }

    @Override
    public String name() {
        return "llm";
    }

    @Override
    public LlmAnswer judge(Scenario s, String question) {
        return answerService.ask(s.premise(), s.fullTruth(), question, s.keywords(), s.judgmentNotes());
    }
}
