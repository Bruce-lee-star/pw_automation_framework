package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

/** 安装/分发失败的分类；CLI 只负责把它映射成统一退出码。 */
public enum McpFailure {
    /** 参数或配置写法错误。 */
    USAGE,
    /** 输入不可读或产物不完整。 */
    INPUT,
    /** 目标已存在且需要显式覆盖。 */
    CONFLICT,
    /** 本机环境不就绪（版本未安装、PATH 缺失、Java/浏览器不可用）。 */
    ENVIRONMENT,
    /** 其它执行失败。 */
    FAILED
}
