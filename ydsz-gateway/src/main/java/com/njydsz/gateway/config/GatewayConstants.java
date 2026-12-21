package com.njydsz.gateway.config;

import com.njydsz.common.auth.constant.AuthHeaderConstants;
import com.njydsz.common.auth.constant.InternalSignatureHeaderConstants;
import com.njydsz.common.core.constant.HeaderConstants;
import com.njydsz.common.domain.constant.DataPermissionHeaderConstants;

/**
 * 网关层内部常量定义。
 *
 * <p>网关与下游服务之间约定的内部请求头常量。网关负责注入这些头，下游服务通过 {@code BaseAuthFilter} 解析。
 *
 * <h3>使用约束</h3>
 *
 * <ul>
 *   <li>所有 X-User-* / X-Internal-* 头在 {@link com.njydsz.gateway.filter.AuthGlobalFilter}
 *       中统一注入，{@link com.njydsz.gateway.config.PathGuard#internalHeaders()} 中定义需剥离的客户端伪造头集合
 *   <li>新增内部头时必须同步更新 PathGuard 列表 + 下游 BaseAuthFilter 解析逻辑
 *   <li>下游服务信任网关的前提是 {@link com.njydsz.common.auth.security.InternalHeaderSigner} 签名校验通过
 * </ul>
 *
 * @since 26.10.01
 * @author ydsz-team
 */
public final class GatewayConstants {

  private GatewayConstants() {
    throw new UnsupportedOperationException("Utility class - do not instantiate");
  }

  /** 链路追踪 ID 请求头（委托 {@link HeaderConstants#TRACE_ID_HEADER}） */
  public static final String HEADER_TRACE_ID = HeaderConstants.TRACE_ID_HEADER;

  /** 用户 ID 请求头（委托 {@link AuthHeaderConstants#X_USER_ID}） */
  public static final String HEADER_USER_ID = AuthHeaderConstants.X_USER_ID;

  /** 用户名请求头（委托 {@link AuthHeaderConstants#X_USERNAME}） */
  public static final String HEADER_USERNAME = AuthHeaderConstants.X_USERNAME;

  /** 用户角色请求头（CSV）（委托 {@link AuthHeaderConstants#X_USER_ROLES}） */
  public static final String HEADER_USER_ROLES = AuthHeaderConstants.X_USER_ROLES;

  /** 用户权限请求头（CSV）（委托 {@link AuthHeaderConstants#X_USER_PERMISSIONS}） */
  public static final String HEADER_USER_PERMISSIONS = AuthHeaderConstants.X_USER_PERMISSIONS;

  /** 内部头签名请求头（委托 {@link InternalSignatureHeaderConstants#X_INTERNAL_SIG}） */
  public static final String HEADER_INTERNAL_SIG = InternalSignatureHeaderConstants.X_INTERNAL_SIG;

  /** 租户 ID 请求头（委托 {@link DataPermissionHeaderConstants#X_TENANT_ID}） */
  public static final String HEADER_TENANT_ID = DataPermissionHeaderConstants.X_TENANT_ID;

  /** 应用 ID 请求头（客户端/接入方标识，用于应用级限流与审计） */
  public static final String HEADER_APP_ID = "X-App-Id";

  /** User-Agent 请求头（客户端浏览器/设备标识，用于访问日志与审计） */
  public static final String HEADER_USER_AGENT = "User-Agent";

  /** 请求唯一标识请求头（委托 {@link HeaderConstants#X_REQUEST_ID}） */
  public static final String HEADER_REQUEST_ID = HeaderConstants.X_REQUEST_ID;

  /**
   * 终端类型请求头（多终端 scope 隔离）。
   *
   * <p>客户端通过此头声明当前终端类型（web/app/api），网关鉴权过滤器校验此头与 JWT 中 deviceType 声明一致，
   * 防止跨终端 token 重用（如 Web 端 token 被 App 端盗用）。
   *
   * <p>取值：{@code web} / {@code app} / {@code api}（大小写不敏感）。
   *
   * @since 26.09.12
   */
  public static final String HEADER_DEVICE_TYPE = "X-Device-Type";

  /** 设备类型透传给下游的内部头 */
  public static final String HEADER_X_DEVICE_TYPE = "X-User-Device-Type";

  /**
   * 内部调用标记请求头（委托 {@link HeaderConstants#X_INTERNAL_CALL}）。
   *
   * <p>必须纳入 {@link PathGuard#internalHeaders()} 剥离集合： 否则外部客户端可自带该头绕过下游
   * {@code @RequireInternal} 校验。
   *
   * @since 26.11.07
   */
  public static final String HEADER_INTERNAL_CALL = HeaderConstants.X_INTERNAL_CALL;
}
