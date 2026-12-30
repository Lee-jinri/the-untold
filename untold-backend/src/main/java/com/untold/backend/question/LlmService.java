package com.untold.backend.question;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Slf4j
@Service
public class LlmService {
	private final WebClient webClient;
	private final String model;
	private final JsonMapper jsonMapper;

	public enum QuestionType { PROPOSITION, OPEN_ENDED, META }

	public enum Verdict { YES, NO, IRRELEVANT }

	/** 쪼개기 결과: 질문 유형 + 명제 목록 */
	public record Decomposition(QuestionType type, List<String> claims) {}

	/** 판정 결과: 명제별 판정 + 매칭된 키워드 */
	public record ClaimJudgment(List<Verdict> verdicts, List<String> matchedKeywords) {}

	public LlmService(
			@Value("${anthropic.api-key}") String apiKey,
			@Value("${anthropic.model}") String model,
			JsonMapper jsonMapper
		) {
		this.model = model;
		this.jsonMapper = jsonMapper;
        this.webClient = WebClient.builder()
        		.baseUrl("https://api.anthropic.com/v1")
        		.defaultHeader("x-api-key", apiKey)
                .defaultHeader("anthropic-version", "2023-06-01")
                .defaultHeader("Content-Type", "application/json")
                .build();
	}

	/** 1. 질문 쪼개기 */
	public Decomposition decompose(String questionText) {
		JsonNode d = callJson(DECOMPOSE_PROMPT, questionText, 300);

		QuestionType type;
		try {
			type = QuestionType.valueOf(d.path("type").asString());
		} catch (IllegalArgumentException e) {
			type = QuestionType.PROPOSITION; // 이상한 값이 오면 명제형으로 처리
		}

		List<String> claims = new ArrayList<>();
		d.path("claims").forEach(n -> claims.add(n.asString()));
		if (type == QuestionType.PROPOSITION && claims.isEmpty()) {
			claims.add(questionText); // 쪼개기 실패하면 질문 그대로 명제로 설정
		}
		return new Decomposition(type, claims);
	}

	/** 2. 명제별 판정 (명제 목록을 한 번에 넘겨서 1회 호출) */
	public ClaimJudgment judgeClaims(String premise, String fullTruth, String questionText, List<String> claims,
			List<String> keywords, String judgmentNotes) {
		String notes = (judgmentNotes != null && !judgmentNotes.isBlank()) ? judgmentNotes : "특별한 주의사항 없음";
		String systemPrompt = JUDGE_PROMPT
				.replace("{{PREMISE}}", premise)
				.replace("{{TRUTH}}", fullTruth)
				.replace("{{NOTES}}", notes)
				.replace("{{KEYWORDS}}", String.join(", ", keywords));

		StringBuilder userText = new StringBuilder("원래 질문: ").append(questionText).append("\n명제:\n");
		for (int i = 0; i < claims.size(); i++) {
			userText.append(i + 1).append(". ").append(claims.get(i)).append("\n");
		}
		
		JsonNode j = callJson(systemPrompt, userText.toString(), 1000);
		List<Verdict> verdicts = parseVerdicts(j);

		// 판정 개수가 명제 개수와 다르면 한 번만 다시 요청
		// (temperature가 0이라 같은 요청은 같은 답이 나오기 쉬워서 개수를 명시해 보낸다)
		if (verdicts.size() != claims.size()) {
			log.warn("명제 {}개인데 판정 {}개 → 재시도", claims.size(), verdicts.size());
			userText.append("\n명제는 ").append(claims.size()).append("개야. results도 반드시 ")
					.append(claims.size()).append("개여야 해.");
			j = callJson(systemPrompt, userText.toString(), 1000);
			verdicts = parseVerdicts(j);
		}
		if (verdicts.size() != claims.size()) {
			throw new IllegalStateException("명제 " + claims.size() + "개인데 판정 " + verdicts.size() + "개: " + claims);
		}
		List<String> matchedKeywords = new ArrayList<>();
		j.path("matchedKeywords").forEach(n -> matchedKeywords.add(n.asString()));

		return new ClaimJudgment(verdicts, matchedKeywords);
	}

	private List<Verdict> parseVerdicts(JsonNode j) {
		List<Verdict> verdicts = new ArrayList<>();
		for (JsonNode r : j.path("results")) {
			String rawVerdict = r.path("verdict").asString();
			Verdict v;
			try {
				v = Verdict.valueOf(rawVerdict.trim().toUpperCase());
			} catch (IllegalArgumentException e) {
				log.warn("알 수 없는 판정값 '{}' → IRRELEVANT 처리", rawVerdict);
				v = Verdict.IRRELEVANT;
			}
			String evidence = r.path("evidence").asString().trim();
			// 근거 문장 없이 NO → 언급이 없는 것으로 보고 IRRELEVANT 처리
			if (v == Verdict.NO && evidence.isEmpty()) {
				v = Verdict.IRRELEVANT;
			}
			verdicts.add(v);
		}
		return verdicts;
	}

	private JsonNode callJson(String systemPrompt, String userText, int maxTokens) {
		String requestBody = jsonMapper.writeValueAsString(Map.of(
				"model", model,
				"max_tokens", maxTokens,
				"temperature", 0,
				"system", systemPrompt,
				"messages", List.of(Map.of("role", "user", "content", userText))));

		String response = webClient.post()
				.uri("/messages")
				.bodyValue(requestBody)
				.retrieve()
				.bodyToMono(String.class)
				.timeout(Duration.ofSeconds(30))
				.block();

        JsonNode root = jsonMapper.readTree(response);
        String rawText = root.path("content").get(0).path("text").asString().trim();
        String cleanText = rawText.replaceAll("```json", "").replaceAll("```", "").trim();
        return jsonMapper.readTree(cleanText);
	}

	private static final String DECOMPOSE_PROMPT = """
			너는 추리 게임 플레이어의 질문을 분석하는 역할이야. 질문의 구조만 분석해.

			===== 1. 질문 유형 =====
			질문의 "말투나 종결 표현"에 속지 말고, "이 질문이 예/아니오로 답변 가능한 명제인가"를 기준으로 판단해.
			- PROPOSITION: 예/아니오로 확인할 수 있는 질문.
			  "~입니까", "~인가요", "~했나요", "~맞나요", "~지요", "~죠", "~일까요" 등 어떤 종결어미든, 사실을 확인하는 질문이면 여기에 해당.
			  "OO가 XX를 했습니까?", "XX를 한 사람이 OO입니까?"처럼 특정 인물/사실을 지목해서 확인하는 질문도 여기에 해당.
			- OPEN_ENDED: "왜 그랬나요", "어떻게 했나요", "누가 그랬나요"처럼 답이 여러 단어/문장으로 설명되어야 하는 질문.
			- META: 게임의 진실이나 사건 내용이 아니라 "키워드", "힌트", "정답", "이 게임의 규칙" 등 게임 시스템 자체를 묻는 질문.
			  META는 이 게임 앱의 시스템(힌트, 키워드, 정답, 점수, 게임 방법)을 묻는 질문만 해당해.
			  사건 속 세계관이나 사회의 규칙을 묻는 질문은 META가 아니라 PROPOSITION이야.
			  (예: "대학교를 졸업하지 않아도 자격을 인정받을 수 있어?"는 PROPOSITION)
			  "누군가", "무언가", "어딘가"처럼 불특정 대상을 가리키는 말이 있어도, 예/아니오로 답할 수 있으면 PROPOSITION이야.
			  ("누가 했어?"는 OPEN_ENDED, "누군가에게 도움을 요청했어?"는 PROPOSITION)

			"누군가", "무언가", "어딘가"처럼 불특정 대상을 가리키는 말이 있어도, 예/아니오로 답할 수 있으면 PROPOSITION이야.
			("누가 했어?"는 OPEN_ENDED, "누군가에게 했어?"는 PROPOSITION)

			===== 2. 명제 쪼개기 (PROPOSITION일 때만) =====
			질문에 서로 다른 사실이 둘 이상 들어 있으면 사실별로 쪼개.
			- 접속: "~이고", "~했고", "~하고", "~며", "~해서 ~했나요"
			- 도구/방법: "A가 B를 방망이로 때렸다" → ["A가 B를 때렸다", "A가 방망이를 사용했다"]
			- 수식: "창문으로 들어온 박민수가 의사야?" → ["박민수가 창문으로 들어왔다", "박민수는 의사다"]
			사실이 하나뿐이면 쪼개지 말고 명제 1개로 둬.
			예: "이영희는 거짓말을 했어?" → ["이영희는 거짓말을 했다"]
			
			다음은 쪼개지 마:
			- 질문이 전제로 깔고 있는 배경("범행 후", "죽기 전에", "사건 당일" 등)은 명제로 만들지 마. 질문이 실제로 확인하려는 사실만 명제로 만들어.
			  예: "박민수는 범행 후 옷을 갈아입었어?" → ["박민수는 범행 후 옷을 갈아입었다"]
			- "같이", "함께"로 묶인 공동 행위는 하나의 명제로 둬.
			  예: "A와 B가 같이 C를 밀쳤어?" → ["A와 B가 같이 C를 밀쳤다"]
			- "~하고 살았다", "~한 채로 지냈다"처럼 앞뒤가 합쳐져 하나의 의미가 되는 표현은 쪼개지 마.
			  예: "B는 능력을 공개하고 살았어?" → ["B는 능력을 공개하고 살았다"]
			- "~없이", "~만", "~하지 않고"처럼 의미를 바꾸는 말은 떼어내지 말고 명제에 그대로 둬.

			각 명제는 주어를 생략하지 않은 평서문으로 써.

			반드시 아래 JSON 형식으로만 답해. 다른 텍스트는 절대 포함하지 마:
			{"type": "PROPOSITION", "claims": ["명제1", "명제2"]}
			OPEN_ENDED나 META면 claims는 빈 배열로 둬.
			""";

	private static final String JUDGE_PROMPT = """
			너는 추리 게임의 진행자야. 아래는 사건의 전체 진실이야:

			{{TRUTH}}

			아래는 플레이어에게 공개된 도입부야. 등장인물을 확인하는 용도로만 쓰고, 판정은 위 진실을 기준으로 해:

			{{PREMISE}}

			플레이어의 원래 질문과, 그 질문을 쪼갠 명제 목록이 주어져.
			각 명제를 위 진실과 대조해서 판정해.

			===== 명제 판정 =====
			명제에 쓰인 단어가 진실 텍스트와 정확히 똑같지 않아도, 의미가 같거나 밀접하게 관련되면 그 사실을 기준으로 판단해.
			예: "동료", "공범", "함께한 사람"은 서로 비슷한 개념으로 취급.
			예: 특정 인물(예: 교주)과 그 인물이 속한 조직(예: 교단)이 함께 어떤 행동을 한 것으로 진실에 나와있다면,
			    명제가 둘 중 어느 쪽을 지칭하든 그 행동에 대해서는 동일하게 판단해.

			단, 사람 이름은 비슷한 개념으로 취급하지 마.
			명제에 나온 이름이 도입부와 진실 어디에도 없으면, 다른 인물을 가리킨다고 짐작하지 말고 IRRELEVANT로 판정해.
			도입부에만 나오는 인물은 사건에 있는 인물이니, 진실의 내용과 대조해서 판정해.
			"범인", "피해자", "남편"처럼 역할이나 관계로 부르는 말은 이름이 아니니 진실에서 누구인지 찾아 판정해.

			- YES: 진실에 명제를 뒷받침하는 내용이 있다.
			- NO: 진실에 명제와 반대되는 내용이 있거나, 진실의 내용상 명제가 성립할 수 없다.
			- IRRELEVANT: 진실만으로는 명제가 참인지 거짓인지 판단할 수 없다.
			  진실에 언급이 없다는 것은 거짓의 근거가 아니야. 언급이 없으면 NO가 아니라 IRRELEVANT야.
			단, 명제의 단어가 진실과 달라도 같은 의미이거나 진실에서 바로 판단할 수 있으면 YES/NO로 판단해.
			
			===== 근거 =====
			YES나 NO로 판정했다면, 판단의 근거가 된 진실 속 문장을 evidence에 그대로 인용해.
			인용할 문장이 없다면 그 명제는 IRRELEVANT로 판정하고 evidence는 빈 문자열로 둬.
			
			===== 이 사건에 대한 추가 규칙 (사실 판정과 키워드 매칭 모두에 적용) =====
			{{NOTES}}

			===== 키워드 매칭 (원래 질문 기준, 신중하게) =====
			아래 키워드 목록 중에서 "원래 질문"이 "직접적으로 지칭하거나 핵심 주제로 다루는" 키워드만 골라줘.
			질문에 등장한 개념과 "밀접하게 연관될 뿐인" 키워드는 포함하지 마.

			예를 들어 질문이 "재산 문제 때문에 숨긴 건가요?"라면:
			- "은폐/사망"처럼 질문이 직접 묻는 핵심 개념은 포함
			- "헌금"은 질문에서 직접 묻지 않았으니 제외 (재산 문제라는 동기만 물었을 뿐, 헌금이라는 구체적 행위를 맞춘 게 아님)

			키워드 매칭 시 주의: 질문에 "조직/집단"(예: 교단, 단체 이름)만 언급되고 그 안의 "특정 개인"(예: 교주)이 직접 언급되지 않았다면 그 개인을 가리키는 키워드는 매칭하지 마.

			키워드 목록: [{{KEYWORDS}}]

			절대 진실을 직접 말하거나 설명하지 마.

			반드시 아래 JSON 형식으로만 답해. 다른 텍스트는 절대 포함하지 마.
			results는 명제의 순서와 개수를 똑같이 맞춰:
			{"results": [{"verdict": "YES", "evidence": "근거가 된 진실 문장"}, {"verdict": "IRRELEVANT", "evidence": ""}],
			 "matchedKeywords": ["직접 관련된 키워드만 배열로, 없으면 빈 배열"]}
			""";
}