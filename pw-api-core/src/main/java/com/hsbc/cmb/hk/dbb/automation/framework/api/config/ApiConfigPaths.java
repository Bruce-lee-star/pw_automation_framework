package com.hsbc.cmb.hk.dbb.automation.framework.api.config;

/**
 * API 侧 {@code application.conf} 的<b>结构路径</b>常量（HOCON 节点名）。
 *
 * <p>与 {@link com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry} 的分工：
 * <ul>
 *   <li>{@code ConfigRegistry} 持有<b>可覆盖的配置键</b>（key / 默认值 / 描述三元组，支持
 *       系统属性、环境变量、配置文件三层覆盖）；</li>
 *   <li>本类只持有<b>配置树的结构节点名</b>——它们描述 {@code application.conf} 里数据放在哪一层，
 *       本身不是可覆盖的键，不能也不应该出现在 {@code ConfigRegistry} 里。</li>
 * </ul>
 *
 * <p>此前两者混在 {@code api.domain.enums.ConfigKeys} 一个枚举里，导致
 * {@code http.connection.timeout} / {@code http.socket.timeout} 两个真键在枚举与注册表各写一份字面量，
 * 注册表改名或改默认值时枚举侧不会报错。现真键一律走 {@code ConfigRegistry}，
 * 结构节点集中在本文，避免再次混用。
 *
 * <p>命名约束由 {@code ApiConfigPathsTest} 守卫：值必须是合法的小写 HOCON 路径段，
 * 且不得与 {@code ConfigRegistry} 中任何已注册键相同。
 */
public final class ApiConfigPaths {

    /** 实体配置树中的默认分支节点。 */
    public static final String DEFAULT = "default";

    /** base URI 节点（其下 {@code default} 为已注册键 {@code api.base.uri.default} 的叶）。 */
    public static final String API_BASE_URI = "api.base.uri";

    /** base path 节点。 */
    public static final String API_BASE_PATH = "api.base.path";

    /** 端点定义节点。 */
    public static final String END_POINTS = "end-points";

    /** 请求头节点。 */
    public static final String HEADERS = "headers";

    /** Cookie 节点。 */
    public static final String COOKIES = "cookies";

    /** 路径参数节点。 */
    public static final String PATH_PARAMS = "path-params";

    /** 表单参数节点。 */
    public static final String FORM_PARAMS = "form-params";

    /** Query 参数节点。 */
    public static final String QUERY_PARAMS = "query-params";

    private ApiConfigPaths() {
    }
}