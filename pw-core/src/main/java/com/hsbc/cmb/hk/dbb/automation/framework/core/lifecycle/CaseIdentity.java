package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 引擎无关的用例身份：caseId 由 L2 唯一生成，一次绑定三处（上下文 / 报告 / 证据）。
 *
 * @param caseId   L2 生成的唯一 ID
 * @param kind     BDD / TDD
 * @param engine   追溯来源：JUNIT4 / JUNIT5 / TESTNG / CUCUMBER
 * @param feature  BDD feature 名 / TDD 类名
 * @param scenario BDD 场景名 / TDD 方法名
 * @param steps    BDD 步骤文本 / TDD 空列表
 * @param tags     标签（不含 @）
 */
public record CaseIdentity(
        String caseId,
        CaseKind kind,
        String engine,
        String feature,
        String scenario,
        List<String> steps,
        List<String> tags) {

    public CaseIdentity {
        if (caseId == null || caseId.isBlank()) {
            throw new IllegalArgumentException("caseId must not be blank");
        }
        if (kind == null) {
            throw new IllegalArgumentException("kind must not be null");
        }
        engine = engine == null || engine.isBlank() ? "UNKNOWN" : engine.trim();
        feature = feature == null ? "" : feature;
        scenario = scenario == null ? "" : scenario;
        steps = safeList(steps);
        tags = safeList(tags);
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
                CaseKind.BDD,
                engine,
                CaseIdGenerator.featureBaseName(featureUri),
                scenario,
                safeList(steps),
                safeList(tags));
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
                CaseKind.TDD,
                engine,
                className,
                methodName,
                List.of(),
                safeList(tags));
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
