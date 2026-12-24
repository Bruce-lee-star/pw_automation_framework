package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 引擎无关的用例身份：caseId 由 L2 唯一生成，一次绑定三处（上下文 / 报告 / 证据）。
 *
 * @param caseId     L2 生成的唯一执行 ID（含时间戳，供报告追踪）
 * @param logicalKey 稳定逻辑键（不含时间戳，供迁移跨轮配对）
 * @param kind       BDD / TDD
 * @param engine     追溯来源：JUNIT4 / JUNIT5 / TESTNG / CUCUMBER / GENERIC
 * @param feature    BDD feature 名 / TDD 类名
 * @param scenario   BDD 场景名 / TDD 方法名
 * @param steps      BDD 步骤文本 / TDD 空列表
 * @param tags       标签（不含 @）
 * @param featurePath BDD feature URI / TDD 类名，供报告追溯原始位置
 */
public record CaseIdentity(
        String caseId,
        String logicalKey,
        CaseKind kind,
        String engine,
                   String feature,
                   String scenario,
                   List<String> steps,
                   List<String> tags,
                   String featurePath) {

    public CaseIdentity {
        if (caseId == null || caseId.isBlank()) {
            throw new IllegalArgumentException("caseId must not be blank");
        }
        if (kind == null) {
            throw new IllegalArgumentException("kind must not be null");
        }
        logicalKey = logicalKey == null || logicalKey.isBlank()
                ? CaseIdGenerator.logical(kind, feature, scenario)
                : logicalKey.trim();
        engine = engine == null || engine.isBlank() ? "UNKNOWN" : engine.trim();
        feature = feature == null ? "" : feature;
        featurePath = featurePath == null ? "" : featurePath;
        scenario = scenario == null ? "" : scenario;
        steps = safeList(steps);
        tags = safeList(tags);
    }

    /** BDD 步骤文本 / TDD 空列表；始终返回不可变副本。 */
    @Override
    public List<String> steps() {
        return List.copyOf(steps);
    }

    /** 标签（不含 @）；始终返回不可变副本。 */
    @Override
    public List<String> tags() {
        return List.copyOf(tags);
    }

    public static CaseIdentity bdd(String engine, String featureUri, int line, String scenario,
                                   Collection<String> steps, Collection<String> tags) {
        return bdd(engine, featureUri, line, scenario, steps, tags, ZonedDateTime.now());
    }

    public static CaseIdentity bdd(String engine, String featureUri, int line, String scenario,
                                   Collection<String> steps, Collection<String> tags,
                                   ZonedDateTime timestamp) {
        return new CaseIdentity(
                CaseIdGenerator.bdd(featureUri, line, scenario, timestamp),
                CaseIdGenerator.logicalBdd(featureUri, line, scenario),
                CaseKind.BDD,
                engine,
                CaseIdGenerator.featureBaseName(featureUri),
                scenario,
                safeList(steps),
                safeList(tags),
                featureUri);
    }

    public static CaseIdentity tdd(String engine, String className, String methodName,
                                   Collection<String> tags) {
        return tdd(engine, className, methodName, null, tags);
    }

    public static CaseIdentity tdd(String engine, String className, String methodName,
                                   String parameterSuffix, Collection<String> tags) {
        return tdd(engine, className, methodName, parameterSuffix, tags, ZonedDateTime.now());
    }

    public static CaseIdentity tdd(String engine, String className, String methodName,
                                   String parameterSuffix, Collection<String> tags,
                                   ZonedDateTime timestamp) {
        return new CaseIdentity(
                CaseIdGenerator.tdd(className, methodName, parameterSuffix, timestamp),
                CaseIdGenerator.logicalTdd(className, methodName, parameterSuffix),
                CaseKind.TDD,
                engine,
                className,
                methodName,
                List.of(),
                safeList(tags),
                className);
    }

    private static List<String> safeList(Collection<String> source) {
        List<String> out = new ArrayList<>();
        if (source != null) {
            for (String item : source) {
                if (item != null && !item.isBlank()) {
                    out.add(item.trim());
                }
            }
        }
        return List.copyOf(out);
    }
}
