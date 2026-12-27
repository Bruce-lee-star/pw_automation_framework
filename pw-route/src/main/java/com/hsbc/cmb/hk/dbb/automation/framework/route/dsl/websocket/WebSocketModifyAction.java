package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

/** 单帧改写动作（package-private）；返回 null 视为透传。 */
@FunctionalInterface
interface WebSocketModifyAction {

    WebSocketFrameDecision apply(WebSocketFrameView frame);
}