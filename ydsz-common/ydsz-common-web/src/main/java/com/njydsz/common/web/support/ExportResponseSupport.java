package com.njydsz.common.web.support;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.njydsz.common.locales.util.I18n;
import com.njydsz.common.web.util.ExportHelper;

/**
 * 导出文件响应写入支持。
 *
 * <p>统一处理 Excel 等二进制导出的响应写入：IO 异常（多为客户端主动断开）仅告警， 其他异常记录错误并在响应未提交时回写
 * 500 状态码。Controller 只负责准备数据与调用本方法，不再各自编写 try-catch。
 *
 * @author ydsz-team
 * @since 26.11.07
 */
@Slf4j
@Component
public class ExportResponseSupport {

  /**
   * 写入 Excel 导出内容到响应。
   *
   * @param response HTTP 响应
   * @param fileName 下载文件名
   * @param content 文件字节内容
   * @param ioWarnKey 客户端断开等 IO 异常的 i18n 告警键（带一个异常消息占位）
   * @param errorKey 其他异常的 i18n 错误键
   */
  public void writeExcel(
      HttpServletResponse response,
      String fileName,
      byte[] content,
      String ioWarnKey,
      String errorKey) {
    try {
      ExportHelper.prepareExcelDownload(response, fileName);
      response.getOutputStream().write(content);
      response.getOutputStream().flush();
    } catch (IOException e) {
      log.warn(I18n.message(ioWarnKey, new Object[] {e.getMessage()}), e);
    } catch (Exception e) {
      log.error(I18n.message(errorKey), e);
      if (!response.isCommitted()) {
        response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      }
    }
  }
}
