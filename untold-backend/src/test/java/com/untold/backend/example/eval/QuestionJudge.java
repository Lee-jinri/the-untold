package com.untold.backend.example.eval;

import com.untold.backend.question.LlmAnswer;

/**
 * 질문에 답하는 "방식" 하나.
 * LLM만 쓰는 방식, LLM + NLI 방식 등을 각각 구현체로 만들어서 같은 테스트로 비교한다.
 */
public interface QuestionJudge {

    /** 결과 파일 이름에 붙는 이름 (예: "llm" → result_llm_20261126_033000.xlsx) */
    String name();

    LlmAnswer judge(Scenario scenario, String question);
}
