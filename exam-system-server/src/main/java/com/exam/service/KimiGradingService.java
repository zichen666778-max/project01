package com.exam.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.exam.dto.ai.ChatMessage;
import com.exam.dto.ai.ChatRequest;
import com.exam.entity.Question;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Kimi AI判卷服务
 * 使用Kimi API进行智能批改和点评
 */
@Service
@Slf4j
public class KimiGradingService {

    @Autowired
    private RestTemplate restTemplate;

    @Value("${kimi.api.base-url}")
    private String baseUrl;

    @Value("${kimi.api.api-key}")
    private String apiKey;

    @Value("${kimi.api.model}")
    private String model;

    @Value("${kimi.api.max-tokens}")
    private Integer maxTokens;

    @Value("${kimi.api.temperature}")
    private Double temperature;

    /**
     * 智能判卷单道题目
     * @param question 题目信息
     * @param userAnswer 用户答案
     * @param maxScore 题目满分
     * @return 判卷结果，包含得分、评语等
     */
    public GradingResult gradeQuestion(Question question, String userAnswer, Integer maxScore) {
        try {
            String prompt = buildGradingPrompt(question, userAnswer, maxScore);
            String response = callKimiAPI(prompt);
            return parseGradingResponse(response, maxScore, question, userAnswer);
        } catch (Exception e) {
            log.warn("AI判卷不可用，启用本地降级评分，题目ID: {}, 原因: {}", question.getId(), e.getMessage());
            // 关键修复：AI不可用时不能直接给0分，否则学生答对也会被判0分
            return localFallbackGrade(question, userAnswer, maxScore);
        }
    }

    /**
     * 本地降级评分（AI服务不可用时的兜底）
     *
     * 设计原则：
     * 1. 绝不因为"AI挂了"就给学生0分——那会让正确答案失去分数
     * 2. 用关键词覆盖率做一个保守估计，宁可给低一点，也不要误判0分
     * 3. 明确标注"系统降级评分，建议教师复核"，保留人工修正的入口
     */
    private GradingResult localFallbackGrade(Question question, String userAnswer, Integer maxScore) {
        String standard = "";
        try {
            if (question.getAnswer() != null && question.getAnswer().getAnswer() != null) {
                standard = question.getAnswer().getAnswer();
            }
        } catch (Exception ignored) {
        }

        String user = userAnswer == null ? "" : userAnswer.trim();
        if (user.isEmpty()) {
            return new GradingResult(0, "未作答。", "未作答");
        }
        if (standard.isEmpty()) {
            // 没有标准答案可比对，给一半分并标注待复核，避免直接判0
            int half = Math.max(1, maxScore / 2);
            return new GradingResult(half,
                    "该题缺少标准答案，系统按一半分值暂计，请教师复核后调整。",
                    "缺少标准答案");
        }

        // 选择题/判断题：直接做字符串比对（含多选排序）
        if ("CHOICE".equals(question.getType())) {
            String a = normalizeChoice(user);
            String b = normalizeChoice(standard);
            return a.equals(b)
                    ? new GradingResult(maxScore, "答案正确。", "与标准答案一致")
                    : new GradingResult(0, "答案与标准答案不一致。", "答案错误");
        }
        if ("JUDGE".equals(question.getType())) {
            String a = normalizeJudge(user);
            String b = normalizeJudge(standard);
            return a.equals(b) && !a.isEmpty()
                    ? new GradingResult(maxScore, "答案正确。", "与标准答案一致")
                    : new GradingResult(0, "答案与标准答案不一致。", "答案错误");
        }

        // 简答题：按关键词（中文二元组）覆盖率估分
        double coverage = keywordCoverage(standard, user);
        int score;
        if (coverage >= 0.85) {
            score = maxScore;
        } else if (coverage >= 0.60) {
            score = (int) Math.round(maxScore * 0.8);
        } else if (coverage >= 0.35) {
            score = (int) Math.round(maxScore * 0.5);
        } else if (coverage >= 0.15) {
            score = (int) Math.round(maxScore * 0.3);
        } else {
            score = 0;
        }
        score = Math.max(0, Math.min(maxScore, score));

        String feedback = String.format(
                "AI阅卷服务暂时不可用，系统已按关键词覆盖率(%.0f%%)自动估分。建议教师复核本题。",
                coverage * 100);
        return new GradingResult(score, feedback, "AI不可用，本地降级评分");
    }

    /**
     * 归一化选择题答案：去空格、统一大写、多选按字母排序
     */
    private String normalizeChoice(String answer) {
        if (answer == null) return "";
        String cleaned = answer.replaceAll("[\\s,，、;；]", "").toUpperCase();
        char[] chars = cleaned.toCharArray();
        java.util.Arrays.sort(chars);
        return new String(chars);
    }

    /**
     * 归一化判断题答案
     */
    private String normalizeJudge(String answer) {
        if (answer == null) return "";
        String a = answer.trim().toUpperCase();
        if (a.equals("T") || a.equals("TRUE") || a.equals("正确") || a.equals("对") || a.equals("1")) {
            return "TRUE";
        }
        if (a.equals("F") || a.equals("FALSE") || a.equals("错误") || a.equals("错") || a.equals("0")) {
            return "FALSE";
        }
        return a;
    }

    /**
     * 计算用户答案对标准答案关键词的覆盖率
     * 中文没有天然分词，这里用"二元组"作为最小关键词单元，简单但够用
     */
    private double keywordCoverage(String standard, String user) {
        String std = standard.replaceAll("[\\s\\p{Punct}，。、；：！？（）《》【】“”‘’]", "");
        String usr = user.replaceAll("[\\s\\p{Punct}，。、；：！？（）《》【】“”‘’]", "");
        if (std.isEmpty()) return 0;
        if (usr.isEmpty()) return 0;
        if (usr.contains(std) || std.contains(usr)) {
            return usr.length() >= std.length() * 0.5 ? 1.0 : 0.6;
        }
        if (std.length() < 2) {
            return usr.contains(std) ? 1.0 : 0.0;
        }
        int total = 0, hit = 0;
        for (int i = 0; i + 2 <= std.length(); i++) {
            String gram = std.substring(i, i + 2);
            total++;
            if (usr.contains(gram)) {
                hit++;
            }
        }
        return total == 0 ? 0 : (double) hit / total;
    }

    /**
     * 生成考试总评和建议
     * @param totalScore 总得分
     * @param maxScore 总满分
     * @param questionCount 题目总数
     * @param correctCount 答对题目数
     * @return 考试总评
     */
    public String generateExamSummary(Integer totalScore, Integer maxScore, Integer questionCount, Integer correctCount) {
        try {
            String prompt = buildSummaryPrompt(totalScore, maxScore, questionCount, correctCount);
            return callKimiAPI(prompt);
        } catch (Exception e) {
            log.error("生成考试总评失败: {}", e.getMessage());
            // 返回默认总评
            double percentage = (double) totalScore / maxScore * 100;
            return String.format("本次考试总分 %d/%d 分（%.1f%%）。建议多加练习，持续提升！", 
                    totalScore, maxScore, percentage);
        }
    }

    /**
     * 构建判卷提示词
     */
    private String buildGradingPrompt(Question question, String userAnswer, Integer maxScore) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一名专业的考试阅卷老师，请对以下题目进行判卷：\n\n");
        
        prompt.append("【题目信息】\n");
        prompt.append("题型：").append(getQuestionTypeText(question.getType())).append("\n");
        prompt.append("题目：").append(question.getTitle()).append("\n");
        prompt.append("标准答案：").append(question.getAnswer().getAnswer()).append("\n");
        prompt.append("满分：").append(maxScore).append("分\n\n");
        
        prompt.append("【学生答案】\n");
        prompt.append(userAnswer.trim().isEmpty() ? "（未作答）" : userAnswer).append("\n\n");
        
        prompt.append("【判卷要求】\n");
        if ("CHOICE".equals(question.getType()) || "JUDGE".equals(question.getType())) {
            prompt.append("- 客观题：答案完全正确得满分，答案错误得0分\n");
        } else if ("TEXT".equals(question.getType())) {
            prompt.append("- 主观题：根据答案的准确性、完整性、逻辑性进行评分\n");
            prompt.append("- 答案要点正确且完整：80-100%分数\n");
            prompt.append("- 答案基本正确但不够完整：60-80%分数\n");
            prompt.append("- 答案部分正确：30-60%分数\n");
            prompt.append("- 答案完全错误或未作答：0分\n");
        }
        
        prompt.append("\n请按以下JSON格式返回判卷结果：\n");
        prompt.append("{\n");
        prompt.append("  \"score\": 实际得分(整数),\n");
        prompt.append("  \"feedback\": \"具体的评价反馈(50字以内)\",\n");
        prompt.append("  \"reason\": \"扣分原因或得分依据(30字以内)\"\n");
        prompt.append("}");
        
        return prompt.toString();
    }

    /**
     * 构建考试总评提示词
     */
    private String buildSummaryPrompt(Integer totalScore, Integer maxScore, Integer questionCount, Integer correctCount) {
        double percentage = (double) totalScore / maxScore * 100;
        
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一名资深的教育专家，请为学生的考试表现提供专业的总评和学习建议：\n\n");
        
        prompt.append("【考试成绩】\n");
        prompt.append("总得分：").append(totalScore).append("/").append(maxScore).append("分\n");
        prompt.append("得分率：").append(String.format("%.1f", percentage)).append("%\n");
        prompt.append("题目总数：").append(questionCount).append("道\n");
        prompt.append("答对题数：").append(correctCount).append("道\n\n");
        
        prompt.append("【要求】\n");
        prompt.append("请提供一份150字左右的考试总评，包括：\n");
        prompt.append("1. 对本次考试表现的客观评价\n");
        prompt.append("2. 指出优势和不足之处\n");
        prompt.append("3. 提供具体的学习建议和改进方向\n");
        prompt.append("4. 给予鼓励和激励\n\n");
        
        prompt.append("请直接返回总评内容，无需特殊格式：");
        
        return prompt.toString();
    }

    /**
     * 调用Kimi API
     */
    private String callKimiAPI(String prompt) {
        // 未配置 Key 时直接失败，交由上层降级，不必空跑一次网络请求
        if (apiKey == null || apiKey.isBlank() || apiKey.startsWith("${")) {
            throw new RuntimeException("未配置 Kimi API Key");
        }

        Exception lastError = null;
        // 最多尝试2次：429限流和偶发超时重试一次往往就能成功
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return doCallKimiAPI(prompt);
            } catch (Exception e) {
                lastError = e;
                boolean rateLimited = e instanceof org.springframework.web.client.HttpStatusCodeException
                        && ((org.springframework.web.client.HttpStatusCodeException) e).getStatusCode().value() == 429;
                if (attempt < 2) {
                    long waitMs = rateLimited ? 1500 : 500;
                    log.warn("Kimi API 调用失败（第{}次，{}），{}ms 后重试: {}",
                            attempt, rateLimited ? "限流429" : e.getMessage(), waitMs, e.getMessage());
                    try {
                        Thread.sleep(waitMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new RuntimeException("Kimi API 调用失败: " +
                (lastError == null ? "未知错误" : lastError.getMessage()), lastError);
    }

    /**
     * 单次 Kimi API 调用
     */
    private String doCallKimiAPI(String prompt) {
        String url = baseUrl + "/chat/completions";

        // 构建请求
        ChatRequest request = ChatRequest.builder()
                .model(model)
                .messages(Arrays.asList(new ChatMessage("user", prompt)))
                .temperature(temperature)
                .maxTokens(maxTokens)
                .build();

        // 设置请求头
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        HttpEntity<String> entity = new HttpEntity<>(JSON.toJSONString(request), headers);

        // 发送请求
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

        if (response.getStatusCode() == HttpStatus.OK) {
            JSONObject jsonResponse = JSON.parseObject(response.getBody());
            JSONArray choices = jsonResponse.getJSONArray("choices");
            if (choices != null && choices.size() > 0) {
                JSONObject choice = choices.getJSONObject(0);
                JSONObject message = choice.getJSONObject("message");
                return message.getString("content");
            }
        }

        throw new RuntimeException("Kimi API调用失败");
    }

    /**
     * 解析判卷响应
     */
    private GradingResult parseGradingResponse(String response, Integer maxScore, Question question, String userAnswer) {
        try {
            // 尝试解析JSON格式的响应（AI有时会用```json包裹，先剥掉）
            String cleaned = response == null ? "" : response.trim();
            if (cleaned.startsWith("```")) {
                cleaned = cleaned.replaceAll("^```[a-zA-Z]*", "").replaceAll("```$", "").trim();
            }
            int jsonStart = cleaned.indexOf('{');
            int jsonEnd = cleaned.lastIndexOf('}');
            if (jsonStart >= 0 && jsonEnd > jsonStart) {
                cleaned = cleaned.substring(jsonStart, jsonEnd + 1);
            }
            JSONObject json = JSON.parseObject(cleaned);
            Integer score = json.getInteger("score");
            String feedback = json.getString("feedback");
            String reason = json.getString("reason");

            // 分数范围检查
            if (score == null || score < 0) score = 0;
            if (score > maxScore) score = maxScore;

            return new GradingResult(score, feedback, reason);
        } catch (Exception e) {
            log.warn("AI返回内容无法解析为JSON，回退本地评分: {}", e.getMessage());
            // 修复：解析失败时不能乱猜分数（旧的文本解析可能把"满分10分"当成得分），直接走本地降级
            return localFallbackGrade(question, userAnswer, maxScore);
        }
    }

    /**
     * 获取题目类型文本
     */
    private String getQuestionTypeText(String type) {
        Map<String, String> typeMap = new HashMap<>();
        typeMap.put("CHOICE", "选择题");
        typeMap.put("JUDGE", "判断题");
        typeMap.put("TEXT", "简答题");
        return typeMap.getOrDefault(type, "未知题型");
    }

    /**
     * 判卷结果内部类
     */
    public static class GradingResult {
        private Integer score;
        private String feedback;
        private String reason;

        public GradingResult(Integer score, String feedback, String reason) {
            this.score = score;
            this.feedback = feedback;
            this.reason = reason;
        }

        // Getters
        public Integer getScore() { return score; }
        public String getFeedback() { return feedback; }
        public String getReason() { return reason; }
    }
} 