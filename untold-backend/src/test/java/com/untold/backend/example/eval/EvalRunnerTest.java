package com.untold.backend.example.eval;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.untold.backend.cases.Case;
import com.untold.backend.cases.CaseRepository;
import com.untold.backend.cases.Keyword;
import com.untold.backend.cases.KeywordRepository;
import com.untold.backend.question.AnswerService;

/**
 * @Tag("eval") 은 mvn test 에서 제외하기 위한 표시
 */
@SpringBootTest
@Tag("eval")
class EvalRunnerTest {

    static final Path TESTCASES = Path.of("src/test/resources/testCases.csv");

    @Autowired
    AnswerService answerService;
    
    @Autowired
    CaseRepository caseRepository;

    @Autowired
    KeywordRepository keywordRepository;
    
    static final String CASE_TITLE = "초능력자 양성 대학 〈초일류대학교〉";

    Scenario loadScenario() {
        Case gameCase = caseRepository.findAll().stream()
                .filter(c -> c.getTitle().equals(CASE_TITLE))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("사건 없음: title=" + CASE_TITLE));
        List<String> keywords = keywordRepository.findByGameCase_Id(gameCase.getId()).stream()
                .map(Keyword::getKeywordText)
                .toList();
        return new Scenario(gameCase.getPremise(), gameCase.getFullTruth(), keywords, gameCase.getJudgmentNotes());
    }

    @Test
    void LLM_평가() throws Exception {
        new EvalRunner(new LlmJudge(answerService), loadScenario()).run(TESTCASES);
    }
    
    @Test
    void LLM_평가2() throws Exception {
        new EvalRunner(new LlmJudge(answerService), loadScenario())
                .run(Path.of("src/test/resources/testCases_2.csv"));
    }

    @Test
    void 결과_비교() throws Exception {
        EvalRunner.compare(
                Path.of("results/result_llm_20261126_055932.xlsx"),       // A
                Path.of("results/result_llm_20261230_224538.xlsx"));  // B
    }
}
