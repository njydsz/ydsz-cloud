package com.njydsz.system.web.controller;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.njydsz.common.audit.annotation.Audit;
import com.njydsz.common.audit.enums.AuditAction;
import com.njydsz.common.audit.enums.AuditType;
import com.njydsz.common.auth.annotation.AuthApiPermission;
import com.njydsz.common.auth.constant.PermissionCodes;
import com.njydsz.common.base.api.ApiVersion;
import com.njydsz.common.core.response.PageResponse;
import com.njydsz.common.core.response.YdszResponse;
import com.njydsz.common.locales.util.I18nMessages;
import com.njydsz.common.safe.idempotent.annotation.Idempotent;
import com.njydsz.common.util.date.DateUtils;
import com.njydsz.common.util.id.IdGenerator;
import com.njydsz.system.domain.feature.FeatureFlagDTO;
import com.njydsz.system.domain.query.FeatureFlagPageQuery;
import com.njydsz.system.domain.vo.FeatureFlagVO;

/**
 * 特性开关管理 REST 控制器（ydsz-system-web） — P1-3 前端 CRUD 补全。
 *
 * <p>提供特性开关的创建、编辑、删除、分页查询等管理能力。
 *
 * <p><b>端点：</b>
 * <ul>
 *   <li>{@code GET    /feature-flag/page}      — 分页查询</li>
 *   <li>{@code POST   /feature-flag}           — 创建特性开关</li>
 *   <li>{@code PUT    /feature-flag}           — 更新特性开关</li>
 *   <li>{@code DELETE /feature-flag/{id}}      — 删除特性开关</li>
 * </ul>
 *
 * <p><b>存储：</b>当前基于内存 ConcurrentHashMap，后续可平滑替换为数据库持久化。
 *
 * <p><b>路径说明（26.11.06 统一）</b>：本 Controller 原映射 {@code /feature-flag}（单数），
 * 与 {@link FeatureFlagController} 的 {@code /feature-flags}（复数）同资源双前缀并存，
 * 增加网关与前端维护成本。现统一为复数 {@code /feature-flags}，并通过类级 {@code @RequestMapping}
 * 的多值声明保留单数路径作为兼容期别名（存量前端调用不受影响）。
 *
 * @author ydsz-team
 * @since 26.10.09
 */
@Slf4j
@ApiVersion("26.10.09")
@RestController
@RequestMapping({"/feature-flags", "/feature-flag"})
@Validated
@Tag(name = "特性开关管理", description = "特性开关 CRUD 管理")
public class FeatureFlagAdminController {

  /** 内存存储 — flagKey → VO（后续可替换为数据库持久化） */
  private static final ConcurrentHashMap<String, FeatureFlagVO> STORE = new ConcurrentHashMap<>();

  /** 自增 ID 种子 */
  private static final AtomicLong ID_SEED = new AtomicLong(1);

  /** 默认每页条数 */
  private static final int DEFAULT_PAGE_SIZE = 20;

  /** 每页条数上限 */
  private static final int MAX_PAGE_SIZE = 100;

  /** 日期格式（与 DateTimeFormatter.ISO_LOCAL_DATE_TIME 等价） */
  private static final String DATE_FMT = "yyyy-MM-dd'T'HH:mm:ss";

  /** 国际化消息工具 */
  private final I18nMessages i18nMessages;

  /**
   * 构造器注入 I18nMessages。
   *
   * @param i18nMessages 国际化消息工具
   */
  public FeatureFlagAdminController(I18nMessages i18nMessages) {
    this.i18nMessages = i18nMessages;
  }

  /**
   * 分页查询特性开关列表。
   *
   * @param query 分页 + 筛选参数
   * @return 分页特性开关列表
   */
  @Operation(summary = "分页查询特性开关")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_CONFIG_VIEW)
  @GetMapping("/page")
  public YdszResponse<PageResponse<List<FeatureFlagVO>>> page(@Valid FeatureFlagPageQuery query) {
    List<FeatureFlagVO> all = STORE.values().stream()
        .filter(vo -> matchesQuery(vo, query))
        .sorted(Comparator.comparing(FeatureFlagVO::getCreatedAt, Comparator.reverseOrder()))
        .collect(Collectors.toList());

    // 内存分页
    int pageNum = normalizePageNum(query.getPageNum());
    int pageSize = normalizePageSize(query.getPageSize());
    int fromIndex = (pageNum - 1) * pageSize;
    int toIndex = Math.min(fromIndex + pageSize, all.size());
    List<FeatureFlagVO> subList = fromIndex < all.size() ? all.subList(fromIndex, toIndex) : List.of();

    log.info("[FeatureFlagAdmin] page query: total={}, page={}/{}", all.size(), pageNum, pageSize);
    return YdszResponse.success(PageResponse.success((long) all.size(), (long) pageNum, (long) pageSize, subList));
  }

  /**
   * 创建特性开关。
   *
   * @param dto 创建请求体
   * @return 创建后的开关 ID
   */
  @Idempotent(key = "ydsz:system:FeatureFlagAdmin:create", ttlSeconds = 5)
  @Audit(
      module = "特性开关",
      type = AuditType.OPERATION,
      action = AuditAction.CREATE,
      content = "'创建开关: ' + #dto.flagKey")
  @Operation(summary = "创建特性开关")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_CONFIG_EDIT)
  @PostMapping
  public YdszResponse<String> create(@Valid @RequestBody FeatureFlagDTO dto) {
    // 校验 key 唯一性
    boolean exists = STORE.values().stream()
        .anyMatch(vo -> vo.getFlagKey().equals(dto.getFlagKey()));
    if (exists) {
      return YdszResponse.error("B90001", i18nMessages.resolve("system.featureflag.key.exists", new Object[] {dto.getFlagKey()}));
    }

    String id = IdGenerator.nextIdStr();
    FeatureFlagVO vo = new FeatureFlagVO();
    vo.setId(id);
    vo.setFlagKey(dto.getFlagKey());
    vo.setFlagName(dto.getFlagName());
    vo.setFlagType(dto.getFlagType());
    vo.setDefaultValue(dto.getDefaultValue());
    vo.setCurrentValue(dto.getCurrentValue());
    vo.setDescription(dto.getDescription());
    vo.setStatus(dto.getStatus() != null ? dto.getStatus() : "ENABLED");
    String now = DateUtils.formatNow(DATE_FMT);
    vo.setCreatedAt(now);
    vo.setUpdatedAt(now);
    STORE.put(id, vo);
    log.info("[FeatureFlagAdmin] created: key={}, id={}", dto.getFlagKey(), id);
    return YdszResponse.success(id);
  }

  /**
   * 更新特性开关。
   *
   * @param dto 更新请求体（含 id）
   * @return 是否更新成功
   */
  @Idempotent(key = "ydsz:system:FeatureFlagAdmin:update", ttlSeconds = 3)
  @Audit(
      module = "特性开关",
      type = AuditType.OPERATION,
      action = AuditAction.UPDATE,
      content = "'更新开关: ' + #dto.id")
  @Operation(summary = "更新特性开关")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_CONFIG_EDIT)
  @PutMapping
  public YdszResponse<Boolean> update(@Valid @RequestBody FeatureFlagDTO dto) {
    if (dto.getId() == null || dto.getId().isBlank()) {
      return YdszResponse.error("B90001", i18nMessages.resolve("system.featureflag.update.id.required"));
    }
    FeatureFlagVO vo = STORE.get(dto.getId());
    if (vo == null) {
      return YdszResponse.error("B90001", i18nMessages.resolve("system.featureflag.not.found", new Object[] {dto.getId()}));
    }
    // 校验 key 唯一性（排除自身）
    boolean keyChanged = !vo.getFlagKey().equals(dto.getFlagKey());
    if (keyChanged && STORE.values().stream().anyMatch(v -> v.getFlagKey().equals(dto.getFlagKey()))) {
      return YdszResponse.error("B90001", i18nMessages.resolve("system.featureflag.key.exists", new Object[] {dto.getFlagKey()}));
    }
    vo.setFlagKey(dto.getFlagKey());
    vo.setFlagName(dto.getFlagName());
    vo.setFlagType(dto.getFlagType());
    vo.setDefaultValue(dto.getDefaultValue());
    vo.setCurrentValue(dto.getCurrentValue());
    vo.setDescription(dto.getDescription());
    vo.setStatus(dto.getStatus() != null ? dto.getStatus() : vo.getStatus());
    vo.setUpdatedAt(DateUtils.formatNow(DATE_FMT));
    STORE.put(dto.getId(), vo);
    log.info("[FeatureFlagAdmin] updated: key={}, id={}", dto.getFlagKey(), dto.getId());
    return YdszResponse.success(Boolean.TRUE);
  }

  /**
   * 删除特性开关。
   *
   * @param id 开关 ID
   * @return 是否删除成功
   */
  @Audit(
      module = "特性开关",
      type = AuditType.OPERATION,
      action = AuditAction.DELETE,
      content = "'删除开关: ' + #id")
  @Operation(summary = "删除特性开关")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "成功"),
      @ApiResponse(responseCode = "401", description = "未登录或 Token 过期"),
      @ApiResponse(responseCode = "403", description = "无权限访问"),
      @ApiResponse(responseCode = "500", description = "服务端内部错误")})
  @AuthApiPermission(apiCodes = PermissionCodes.SYSTEM_CONFIG_EDIT)
  @DeleteMapping("/{id}")
  public YdszResponse<Boolean> delete(@PathVariable String id) {
    FeatureFlagVO removed = STORE.remove(id);
    if (removed == null) {
      return YdszResponse.error("B90001", i18nMessages.resolve("system.featureflag.not.found", new Object[] {id}));
    }
    log.info("[FeatureFlagAdmin] deleted: key={}, id={}", removed.getFlagKey(), id);
    return YdszResponse.success(Boolean.TRUE);
  }

  /**
   * 判断开关是否命中分页查询条件（任一条件为空即视为命中）。
   *
   * @param vo 特性开关
   * @param query 查询条件
   * @return 是否命中
   */
  private boolean matchesQuery(FeatureFlagVO vo, FeatureFlagPageQuery query) {
    boolean flagKeyMatched = query.getFlagKey() == null || vo.getFlagKey().contains(query.getFlagKey());
    boolean flagNameMatched =
        query.getFlagName() == null || vo.getFlagName().contains(query.getFlagName());
    boolean typeMatched = query.getFlagType() == null || query.getFlagType().equals(vo.getFlagType());
    boolean statusMatched = query.getStatus() == null || query.getStatus().equals(vo.getStatus());
    return flagKeyMatched && flagNameMatched && typeMatched && statusMatched;
  }

  /**
   * 归一化页码。
   *
   * @param pageNum 原始页码
   * @return 有效页码（>= 1）
   */
  private int normalizePageNum(Integer pageNum) {
    return (pageNum != null && pageNum > 0) ? pageNum : 1;
  }

  /**
   * 归一化每页条数。
   *
   * @param pageSize 原始每页条数
   * @return 有效每页条数（1..100，默认值）
   */
  private int normalizePageSize(Integer pageSize) {
    if (pageSize != null && pageSize > 0 && pageSize <= MAX_PAGE_SIZE) {
      return pageSize;
    }
    return DEFAULT_PAGE_SIZE;
  }
}
