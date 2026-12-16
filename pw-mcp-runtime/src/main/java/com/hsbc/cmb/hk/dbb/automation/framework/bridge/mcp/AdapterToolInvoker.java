package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.cli.SkeletonCli;

import java.util.Map;

/**
 * 把骨架 / 浏览器 / API 三个适配器装配成一个工具执行面。
 *
 * <p>这一层只做"按工具名选宿主"和"把宿主自己的返回类型翻成 {@link ToolInvoker.Result}"，
 * 不含治理、审计、进度、组帧——那些仍留在协议层唯一的出入口上。</p>
 */
final class AdapterToolInvoker implements ToolInvoker {

    /** 业务文案查询无状态，单例即可；表由 {@link PageNls} 懒加载。 */
    private static final NlsToolAdapter NLS_QUERY = new NlsToolAdapter();

    private final SkeletonToolAdapter adapter;
    private final BrowserToolAdapter browser;
    private final ApiToolAdapter api;

    private AdapterToolInvoker(SkeletonToolAdapter adapter, BrowserToolAdapter browser,
                               ApiToolAdapter api) {
        this.adapter = adapter;
        this.browser = browser == null ? BrowserToolAdapter.unavailable() : browser;
        this.api = api == null ? ApiToolAdapter.unavailable() : api;
    }

    static ToolInvoker of(SkeletonToolAdapter adapter, BrowserToolAdapter browser, ApiToolAdapter api) {
        if (adapter == null) {
            throw new IllegalArgumentException("skeleton tool adapter must not be null");
        }
        return new AdapterToolInvoker(adapter, browser, api);
    }

    @Override
    public Capabilities capabilities() {
        return capabilitiesOf(browser, api);
    }

    /**
     * 能力快照的唯一装配点：无宿主（{@code null}）按 {@code unavailable()} 归一，
     * 避免调用方各自写 {@code == null} 判断后得出不同结论。
     */
    static Capabilities capabilitiesOf(BrowserToolAdapter browser, ApiToolAdapter api) {
        BrowserToolAdapter b = browser == null ? BrowserToolAdapter.unavailable() : browser;
        ApiToolAdapter a = api == null ? ApiToolAdapter.unavailable() : api;
        return new Capabilities(b.isAvailable(), b.isPoisoned(), b.poisonReason(),
                b.supportsSecretFilling(), a.isAvailable());
    }

    @Override
    public Rejection rejection(String tool) {
        //  每条拒绝的码与文案都是对外契约，逐字保持，不在这里改口径。
        if (McpToolCatalog.isHostTool(tool) && !browser.isAvailable()) {
            return new Rejection(McpProtocol.INVALID_PARAMS,
                    "browser tool is not enabled: start the server with "
                            + "-Dpw.mcp.browser=<BrowserToolHost implementation class>");
        }
        if (McpToolCatalog.FILL_CONFIGURED_PASSWORD.equals(tool) && !browser.supportsSecretFilling()) {
            return new Rejection(McpProtocol.METHOD_NOT_FOUND,
                    "configured-password tool requires a business SecretProvider on the server classpath");
        }
        if (McpToolCatalog.CALL_API.equals(tool) && !api.isAvailable()) {
            return new Rejection(McpProtocol.METHOD_NOT_FOUND,
                    "call_api requires a business ApiOperationProvider on the server classpath");
        }
        return null;
    }

    @Override
    public Map<String, String> governanceAttributes(String tool, JsonNode arguments) {
        return browser.governanceAttributes(tool, arguments);
    }

    @Override
    public Map<String, String> governanceDigests(String tool, JsonNode arguments) {
        return browser.governanceDigests(tool, arguments);
    }

    @Override
    public Result invoke(String tool, JsonNode arguments) throws Exception {
        if (McpToolCatalog.CALL_API.equals(tool)) {
            ApiToolAdapter.Result outcome = api.call(arguments);
            if (outcome.argumentError() != null) {
                return Result.argument(outcome.argumentError());
            }
            boolean isError = outcome.isError();
            return Result.ok(outcome.text(), isError, null,
                    isError ? McpProtocol.firstLine(outcome.text()) : "");
        }
        if (McpToolCatalog.isHostTool(tool)) {
            BrowserToolAdapter.Result outcome = browser.call(tool, arguments);
            if (outcome.argumentError() != null) {
                return Result.argument(outcome.argumentError());
            }
            boolean isError = outcome.isError();
            return Result.ok(outcome.text(), isError, outcome.imageBase64(),
                    isError ? McpProtocol.firstLine(outcome.text()) : "");
        }
        return invokeTextTool(tool, arguments);
    }

    /**
     * 文本工具：骨架类走 CLI 退出码，文案查询走无状态表。
     *
     * <p>{@code EXIT_INPUT_ERROR} 仍要映射成 -32602 而不是工具失败——输入被拒是调用方的问题，
     * 客户端按参数错误处理才能自己改参数重试。</p>
     */
    private Result invokeTextTool(String tool, JsonNode arguments) throws Exception {
        Integer nlsLimit = null;
        SkeletonToolAdapter.Outcome outcome;
        switch (tool) {
            case McpToolCatalog.PROMPT -> outcome =
                    adapter.prompt(McpProtocol.text(arguments.get("skeletonJson")));
            case McpToolCatalog.CHECK -> outcome = adapter.check(
                    McpProtocol.text(arguments.get("skeletonJson")),
                    McpProtocol.text(arguments.get("suggestionText")));
            case McpToolCatalog.ANALYZE_REQUIREMENT -> outcome =
                    adapter.analyzeRequirement(McpProtocol.text(arguments.get("requirementText")));
            case McpToolCatalog.PLAN_REQUIREMENT -> outcome =
                    adapter.planRequirement(McpProtocol.text(arguments.get("requirementText")));
            case McpToolCatalog.VERIFY_PLAN -> outcome =
                    adapter.verifyPlan(McpProtocol.text(arguments.get("planJson")));
            case McpToolCatalog.NLS -> {
                nlsLimit = arguments.has("limit")
                        ? McpProtocol.integer(arguments.get("limit"), "limit") : null;
                outcome = NLS_QUERY.query(McpProtocol.text(arguments.get("op")),
                        McpProtocol.text(arguments.get("key")), McpProtocol.text(arguments.get("text")),
                        McpProtocol.text(arguments.get("prefix")), nlsLimit);
            }
            default -> {
                return Result.protocol(McpProtocol.METHOD_NOT_FOUND,
                        "tool is exposed but not wired: " + tool);
            }
        }
        if (outcome.cliExit() == SkeletonCli.EXIT_INPUT_ERROR) {
            return Result.argument("CLI rejected input: " + McpProtocol.firstLine(outcome.diagnostics()));
        }
        boolean isError = outcome.cliExit() != SkeletonCli.EXIT_OK;
        return Result.ok(outcome.text(), isError, null,
                isError ? McpProtocol.firstLine(outcome.diagnostics()) : "");
    }
}