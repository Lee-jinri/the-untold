package com.untold.backend.example.eval;

import java.util.List;

/** 사건 하나의 정보 (LlmService.ask 에 넘기는 값들) */
public record Scenario(String premise, String fullTruth, List<String> keywords, String judgmentNotes) {
}
