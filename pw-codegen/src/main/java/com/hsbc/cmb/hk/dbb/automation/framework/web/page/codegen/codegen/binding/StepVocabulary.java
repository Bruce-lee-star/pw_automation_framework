package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 业务步骤词表：把录制出来的「控件动作序列」抬升成「本仓已有的业务步骤」。
 *
 * <h2>为什么映射必须以数据形式存在，而不写进生成器</h2>
 * <p>"填这两个框再点登录，等于 {@code logon DBB "..." environment as user "..."}"这句话只对某个仓成立。
 * 写成代码就是把业务知识塞进框架底座：换个仓要么悄悄不生效，要么生成一句没人定义的步骤。
 * 所以这里只实现<b>格式与判定</b>，词表由使用方给文件——框架不认识任何一个页面或类名。</p>
 *
 * <h2>为什么一条规则匹配的是一段序列</h2>
 * <p>录制的粒度是控件，交付的粒度是业务：{@code NAVIGATE + FILL + FILL + CLICK} 才是"登录"这一件事。
 * 只按单个动作映射，永远抬不到业务层。因此规则按<b>最长匹配</b>消费一段命令，
 * 匹配不上的命令回落为现有的低层步骤，并在生成结果里显示为缺口。</p>
 *
 * <h2>为什么规则要声明 {@code definedBy}</h2>
 * <p>抬升后的句子如果在本仓<b>已经有 step 定义</b>，生成的 Glue 就一个字都不能写——写了就是
 * {@code DuplicateStepDefinition}，整个套件起不来。{@code definedBy} 把"这句归谁"记在数据里，
 * 适配器据此决定要不要生成 Glue 方法；没有它，抬升只会把重复定义偷偷带进产物。</p>
 */
public final class StepVocabulary {

    /** 默认从该属性读取词表文件；未设置即保持旧的录制级生成。 */
    public static final String PROPERTY = "pw.codegen.steps.map";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<String> ACTIONS = List.of("NAVIGATE", "CLICK", "FILL", "SELECT", "CHECK", "UNCHECK",
            "WAIT", "ASSERT_VISIBLE", "ASSERT_TEXT", "SWITCH_TO_POPUP");

    private static final List<String> KEYWORDS = List.of("Given", "When", "Then", "And", "But");

    private final List<Rule> rules;

    private StepVocabulary(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** 空的词表：所有命令按低层步骤生成（与引入抬升之前的行为一致）。 */
    public static StepVocabulary empty() {
        return new StepVocabulary(List.of());
    }

    /** 按属性 {@link #PROPERTY} 取词表；未配置时返回空词表。 */
    public static StepVocabulary configured() {
        String path = System.getProperty(PROPERTY);
        if (path == null || path.isBlank()) {
            return empty();
        }
        try {
            return load(Path.of(path.trim()));
        } catch (IOException e) {
            throw new IllegalArgumentException("step vocabulary is not readable: " + path + " (" + e.getMessage() + ")", e);
        }
    }

    /**
     * 读取并校验词表。
     *
     * <p>校验失败一律抛出：词表写错如果只是"不生效"，生成出来的场景会悄悄退回录制词汇，
     * 而使用者以为自己在用业务词汇——这种沉默的错误比生成失败贵得多。</p>
     */
    public static StepVocabulary load(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        String json = Files.readString(file, StandardCharsets.UTF_8);
        JsonNode root = MAPPER.readTree(json);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("step vocabulary must be a JSON object: " + file);
        }
        JsonNode array = root.get("rules");
        if (array == null || !array.isArray() || array.isEmpty()) {
            throw new IllegalArgumentException("step vocabulary has no rules: " + file);
        }
        List<Rule> rules = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (JsonNode node : array) {
            Rule rule = rule(node, file);
            if (ids.contains(rule.id())) {
                throw new IllegalArgumentException("duplicate rule id '" + rule.id() + "' in " + file);
            }
            ids.add(rule.id());
            rules.add(rule);
        }
        //  长规则优先：三条动作压成一句，必须比单条动作的规则先匹配，否则永远匹配不到
        rules.sort((left, right) -> right.slots().size() != left.slots().size()
                ? right.slots().size() - left.slots().size()
                : Integer.compare(right.priority(), left.priority()));
        return new StepVocabulary(rules);
    }

    private static Rule rule(JsonNode node, Path file) {
        String id = text(node, "id", file);
        int priority = node.has("priority") ? node.get("priority").asInt() : 0;
        JsonNode slotsNode = node.get("match");
        if (slotsNode == null || !slotsNode.isArray() || slotsNode.isEmpty()) {
            throw new IllegalArgumentException("rule '" + id + "' has no match[] in " + file);
        }
        List<Slot> slots = new ArrayList<>();
        for (JsonNode slotNode : slotsNode) {
            String action = text(slotNode, "action", file).toUpperCase(Locale.ROOT);
            if (!ACTIONS.contains(action)) {
                throw new IllegalArgumentException("rule '" + id + "' uses unknown action '" + action
                        + "'; known: " + ACTIONS);
            }
            String target = slotNode.has("target") ? slotNode.get("target").asText() : null;
            if (target != null) {
                //  提前编译：正则写错时在加载期就失败，而不是运行时静默不匹配
                Pattern.compile(target);
            }
            String url = slotNode.has("url") ? slotNode.get("url").asText() : null;
            if (url != null) {
                if (!"NAVIGATE".equals(action)) {
                    throw new IllegalArgumentException("rule '" + id + "' puts a url constraint on " + action
                            + "; only NAVIGATE carries a url — such a rule could never match");
                }
                Pattern.compile(url);
            }
            slots.add(new Slot(action, target, url));
        }
        JsonNode emitNode = node.get("emit");
        if (emitNode == null || !emitNode.isObject()) {
            throw new IllegalArgumentException("rule '" + id + "' has no emit object in " + file);
        }
        String keyword = text(emitNode, "keyword", file);
        if (!KEYWORDS.contains(keyword)) {
            throw new IllegalArgumentException("rule '" + id + "' emits unknown keyword '" + keyword
                    + "'; known: " + KEYWORDS);
        }
        String phrase = text(emitNode, "phrase", file);
        JsonNode argsNode = emitNode.get("args");
        List<String> args = new ArrayList<>();
        if (argsNode != null && argsNode.isArray()) {
            for (JsonNode argNode : argsNode) {
                args.add(argNode.asText());
            }
        }
        long placeholders = phrase.chars().filter(ch -> ch == '{').count();
        if (placeholders != args.size()) {
            throw new IllegalArgumentException("rule '" + id + "': phrase has " + placeholders
                    + " placeholder(s) but args has " + args.size() + "; they must line up (" + phrase + ")");
        }
        String definedBy = emitNode.has("definedBy") ? emitNode.get("definedBy").asText(null) : null;
        return new Rule(id, priority, slots, new Emit(keyword, phrase, args, definedBy));
    }

    private static String text(JsonNode node, String field, Path file) {
        JsonNode value = node.get(field);
        if (value == null || value.asText().isBlank()) {
            throw new IllegalArgumentException("step vocabulary is missing '" + field + "' in " + file);
        }
        return value.asText();
    }

    /** 一个槽位：某一类动作，可选的目标定位约束、可选的 URL 约束（仅 NAVIGATE）。 */
    public record Slot(String action, String targetPattern, String urlPattern) {
    }

    /** 产出：关键字、句式、实参来源（{@code const:...} 或 {@code value:0} / {@code url:0} / {@code option:0}）。 */
    public record Emit(String keyword, String phrase, List<String> args, String definedBy) {
        public Emit {
            args = List.copyOf(args);
        }
    }

    /** 一条抬升规则。 */
    public record Rule(String id, int priority, List<Slot> slots, Emit emit) {
        public Rule {
            slots = List.copyOf(slots);
        }
    }

    /**
     * 一次成功的抬升。
     *
     * @param consumed  这条规则吃掉了多少条命令
     * @param definedBy 本仓已有的 step 定义（非空表示不要再生成 Glue/Steps）
     */
    public record Lifted(String ruleId, String keyword, String phrase, List<String> args, int consumed,
                         String definedBy) {
        public Lifted {
            args = List.copyOf(args);
        }

        /** 这句是否已经由本仓自己实现过。 */
        public boolean alreadyDefined() {
            return definedBy != null && !definedBy.isBlank();
        }
    }

    /** 词表里是否有任何规则。 */
    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** 规则条数（体检/日志用）。 */
    public int size() {
        return rules.size();
    }

    /**
     * 从 {@code index} 起尝试抬升。
     *
     * @return 命中的最长规则；没有命中返回空（调用方回落为低层步骤）
     */
    public Optional<Lifted> lift(List<Command> commands, int index) {
        if (rules.isEmpty() || index < 0 || index >= commands.size()) {
            return Optional.empty();
        }
        for (Rule rule : rules) {
            if (index + rule.slots().size() > commands.size()) {
                continue;
            }
            if (!matches(rule, commands, index)) {
                continue;
            }
            List<String> args = new ArrayList<>();
            boolean resolved = true;
            for (String source : rule.emit().args()) {
                String value = resolve(source, commands, index);
                if (value == null) {
                    resolved = false;
                    break;
                }
                args.add(value);
            }
            if (!resolved) {
                //  参数取不到就不抬升：宁可生成低层步骤，也不要生成一句参数为空的业务步骤
                continue;
            }
            return Optional.of(new Lifted(rule.id(), rule.emit().keyword(), rule.emit().phrase(),
                    args, rule.slots().size(), rule.emit().definedBy()));
        }
        return Optional.empty();
    }

    private static boolean matches(Rule rule, List<Command> commands, int index) {
        for (int offset = 0; offset < rule.slots().size(); offset++) {
            Slot slot = rule.slots().get(offset);
            Command command = commands.get(index + offset);
            if (command.action() == null || !slot.action().equals(command.action().name())) {
                return false;
            }
            if (slot.targetPattern() != null) {
                String canonical = canonical(command);
                if (canonical == null || !Pattern.compile(slot.targetPattern()).matcher(canonical).find()) {
                    return false;
                }
            }
            if (slot.urlPattern() != null) {
                Object url = command.params() == null ? null : command.params().get("url");
                if (url == null || !Pattern.compile(slot.urlPattern()).matcher(String.valueOf(url)).find()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String canonical(Command command) {
        LocatorSpec target = command.target();
        return target == null ? null : target.canonical();
    }

    /** 解析实参来源：{@code const:} 取字面值，{@code value:0} 取第 0 条命令的 {@code value} 参数。 */
    private static String resolve(String source, List<Command> commands, int index) {
        if (source == null || source.isBlank()) {
            return null;
        }
        int colon = source.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String kind = source.substring(0, colon).trim();
        String spec = source.substring(colon + 1).trim();
        if ("const".equals(kind)) {
            return spec;
        }
        int offset;
        try {
            offset = Integer.parseInt(spec);
        } catch (NumberFormatException e) {
            return null;
        }
        if (index + offset >= commands.size()) {
            return null;
        }
        Command command = commands.get(index + offset);
        Object raw = command.params() == null ? null : command.params().get(kind);
        return raw == null ? null : String.valueOf(raw);
    }
}