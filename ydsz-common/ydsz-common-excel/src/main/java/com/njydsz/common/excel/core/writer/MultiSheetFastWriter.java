package com.njydsz.common.excel.core.writer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.njydsz.common.excel.annotation.ExcelProperty;
import com.njydsz.common.excel.core.util.ColumnOrderResolver;
import com.njydsz.common.excel.support.mh.MHFieldAccessor;

import static com.njydsz.common.excel.core.writer.OoxmlPackShared.SHEET_FOOTER;
import static com.njydsz.common.excel.core.writer.OoxmlPackShared.SHEET_HEADER;

/**
 * 多 Sheet 快速写入器 — 一次生成包含多个 Sheet 的 xlsx 工作簿。
 *
 * <p>与单 Sheet 的 {@link SuperFastExcelWriter} 相比，本类额外处理多 Sheet 共享 SST、workbook.xml
 * 多 sheet 声明、rels 与 Content_Types 的多 Override。每 Sheet 可独立指定数据类型。
 *
 * <h3>使用示例</h3>
 *
 * <pre>{@code
 * ExcelFacade.writeMultiSheet(outputStream)
 *     .sheet("用户", User.class, users)
 *     .sheet("部门", Department.class, departments)
 *     .finish();
 * }</pre>
 *
 * @author ydsz-team
 * @since 26.10.01
 */
public class MultiSheetFastWriter {

  // 共享 OOXML 常量引用（实质指向 OoxmlPackShared 的字节数组）
  private static final byte[] RELS = OoxmlPackShared.ROOT_RELS;
  private static final byte[] THEME = OoxmlPackShared.THEME;
  private static final byte[] STYLES = OoxmlPackShared.STYLES;

  private final OutputStream out;
  private final List<SheetData<?>> sheets = new ArrayList<>(4);

  public MultiSheetFastWriter(OutputStream out) {
    this.out = out;
  }

  /**
   * 添加一个 Sheet。
   *
   * @param sheetName Sheet 名称
   * @param clazz 数据类型
   * @param data 数据列表
   * @param <T> 数据类型
   * @return 当前实例，支持链式调用
   */
  public <T> MultiSheetFastWriter sheet(String sheetName, Class<T> clazz, List<T> data) {
    sheets.add(SheetData.of(sheetName, clazz, data != null ? data : new ArrayList<>(0)));
    return this;
  }

  /**
   * 执行写入。
   *
   * @throws IOException 写入异常
   */
  public void finish() throws IOException {
    if (sheets.isEmpty()) {
      throw new IllegalStateException("At least one sheet must be added");
    }
    writeAllSheets();
  }

  private void writeAllSheets() throws IOException {
    int sheetCount = sheets.size();
    SharedStringsTable sst = new SharedStringsTable();
    byte[][] sheetXmls = new byte[sheetCount][];
    String[] sheetNames = new String[sheetCount];

    for (int s = 0; s < sheetCount; s++) {
      SheetData<?> sheetData = sheets.get(s);
      sheetNames[s] = sanitizeSheetName(sheetData.getSheetName(), s);
      ByteArrayOutputStream sheetBos = new ByteArrayOutputStream(64 * 1024);
      sheetBos.write(SHEET_HEADER);
      writeSheetContent(sheetBos, sheetData, sst);
      sheetBos.write(SHEET_FOOTER);
      sheetXmls[s] = sheetBos.toByteArray();
    }

    try (ZipOutputStream zipOut = new ZipOutputStream(out)) {
      zipOut.putNextEntry(new ZipEntry("[Content_Types].xml"));
      writeContentTypes(zipOut, sheetCount);

      zipOut.putNextEntry(new ZipEntry("_rels/.rels"));
      zipOut.write(RELS);

      zipOut.putNextEntry(new ZipEntry("xl/_rels/workbook.xml.rels"));
      writeWorkbookRels(zipOut, sheetCount);

      zipOut.putNextEntry(new ZipEntry("xl/workbook.xml"));
      writeWorkbookXml(zipOut, sheetNames);

      zipOut.putNextEntry(new ZipEntry("xl/styles.xml"));
      zipOut.write(STYLES);

      if (sst.getCount() > 0) {
        zipOut.putNextEntry(new ZipEntry("xl/sharedStrings.xml"));
        zipOut.write(sst.buildXml());
      }

      zipOut.putNextEntry(new ZipEntry("xl/theme/theme1.xml"));
      zipOut.write(THEME);

      for (int s = 0; s < sheetCount; s++) {
        zipOut.putNextEntry(new ZipEntry("xl/worksheets/sheet" + (s + 1) + ".xml"));
        zipOut.write(sheetXmls[s]);
      }
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void writeSheetContent(ByteArrayOutputStream bos, SheetData sheetData,
      SharedStringsTable sst) throws IOException {
    Class<?> clazz = sheetData.getClazz();
    List<SheetFieldMeta> fields = analyzeFields(clazz);

    if (hasColumnWidths(fields)) {
      bos.write(buildColsXml(fields));
    }

    writeHeaderRow(bos, fields);

    List data = sheetData.getData();
    int size = data.size();
    for (int i = 0; i < size; i++) {
      Object rowObj = data.get(i);
      if (rowObj == null) {
        continue;
      }
      writeDataRow(bos, i + 2, rowObj, fields);
    }
  }

  private List<SheetFieldMeta> analyzeFields(Class<?> clazz) {
    List<SheetFieldMeta> result = new ArrayList<>(16);

    // 使用统一的列排序解析器（替代原 <=10000 魔法数判断）
    List<Field> orderedFields =
        ColumnOrderResolver.resolveOrderedFields(clazz);

    int compactIdx = 0;
    for (Field field : orderedFields) {
      ExcelProperty prop = field.getAnnotation(ExcelProperty.class);
      if (prop == null) {
        continue;
      }

      SheetFieldMeta info = new SheetFieldMeta();
      info.field = field;
      info.compactIndex = compactIdx;

      String value = prop.value();
      info.headerName = (value != null && !value.isEmpty()) ? value : field.getName();

      try {
        info.getter = MHFieldAccessor.getGetter(clazz, field);
      } catch (Exception e) {
        info.getter = field::get;
        field.setAccessible(true);
      }

      if (prop.width() > 0) {
        info.width = (short) prop.width();
      }

      // 设置公式（如有）
      String formulaExpr = prop.formula();
      if (formulaExpr != null && !formulaExpr.isEmpty()) {
        info.formula = formulaExpr;
      }

      result.add(info);
      compactIdx++;
    }

    return result;
  }

  private void writeHeaderRow(ByteArrayOutputStream bos, List<SheetFieldMeta> fields)
      throws IOException {
    StringBuilder sb = new StringBuilder(fields.size() * 64);
    sb.append("<row r=\"1\">");
    for (int col = 0; col < fields.size(); col++) {
      String ref = convertToCellRef(0, col);
      String header = escapeXml(fields.get(col).headerName);
      sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t>");
      sb.append(header);
      sb.append("</t></is></c>");
    }
    sb.append("</row>\n");
    bos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private void writeDataRow(ByteArrayOutputStream bos, int rowNum, Object rowObj,
      List<SheetFieldMeta> fields) throws IOException {
    StringBuilder sb = new StringBuilder(fields.size() * 64);
    sb.append("<row r=\"").append(rowNum).append("\">");
    for (int col = 0; col < fields.size(); col++) {
      String ref = convertToCellRef(rowNum - 1, col);
      SheetFieldMeta info = fields.get(col);
      try {
        Object value = info.getter.get(rowObj);
        // 公式单元格处理
        if (info.formula != null && !info.formula.isEmpty()) {
          appendFormulaCell(sb, ref, info.formula, value);
        } else {
          appendCell(sb, ref, value);
        }
      } catch (Exception e) {
        sb.append("<c r=\"").append(ref).append("\"/>");
      }
    }
    sb.append("</row>\n");
    bos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private void appendCell(StringBuilder sb, String ref, Object value) {
    if (value == null) {
      sb.append("<c r=\"").append(ref).append("\"/>");
      return;
    }

    if (value instanceof Number) {
      sb.append("<c r=\"").append(ref).append("\"><v>");
      sb.append(value.toString());
      sb.append("</v></c>");
    } else if (value instanceof Boolean) {
      sb.append("<c r=\"").append(ref).append("\" t=\"b\"><v>");
      sb.append(((Boolean) value) ? "1" : "0");
      sb.append("</v></c>");
    } else {
      sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t>");
      sb.append(escapeXml(value.toString()));
      sb.append("</t></is></c>");
    }
  }

  /**
   * 写入公式单元格 — 产出 &lt;c r="REF"&gt;&lt;f&gt;FORMULA&lt;/f&gt;&lt;v&gt;CACHED&lt;/v&gt;&lt;/c&gt; 双节点。
   */
  private void appendFormulaCell(StringBuilder sb, String ref, String formula, Object cachedValue) {
    String cached = (cachedValue == null) ? "" : cachedValue.toString();
    sb.append("<c r=\"").append(ref).append("\">");
    sb.append("<f>").append(escapeXml(formula)).append("</f>");
    sb.append("<v>").append(escapeCachedValue(cached)).append("</v>");
    sb.append("</c>");
  }

  /** 缓存值转义（防止 <v/> 首字符小于号等破坏 XML） */
  private static String escapeCachedValue(String v) {
    if (v == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(v.length());
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      switch (c) {
        case '&':
          sb.append("&amp;");
          break;
        case '<':
          sb.append("&lt;");
          break;
        case '>':
          sb.append("&gt;");
          break;
        default:
          sb.append(c);
      }
    }
    return sb.toString();
  }

  private String sanitizeSheetName(String name, int sheetIndex) {
    if (name == null || name.trim().isEmpty()) {
      return "Sheet" + (sheetIndex + 1);
    }
    String cleaned = name.replaceAll("[/\\\\?*\\[\\]]", "_");
    if (cleaned.length() > 31) {
      cleaned = cleaned.substring(0, 31);
    }
    return cleaned.isEmpty() ? "Sheet" + (sheetIndex + 1) : cleaned;
  }

  private boolean hasColumnWidths(List<SheetFieldMeta> fields) {
    for (SheetFieldMeta info : fields) {
      if (info.width != null) {
        return true;
      }
    }
    return false;
  }

  private byte[] buildColsXml(List<SheetFieldMeta> fields) {
    StringBuilder sb = new StringBuilder(fields.size() * 48);
    sb.append("<cols>");
    for (int col = 0; col < fields.size(); col++) {
      if (fields.get(col).width == null) {
        continue;
      }
      int one = col + 1;
      sb.append("<col min=\"").append(one)
          .append("\" max=\"").append(one)
          .append("\" width=\"").append(fields.get(col).width)
          .append("\" customWidth=\"1\"/>");
    }
    sb.append("</cols>");
    return sb.toString().getBytes(StandardCharsets.UTF_8);
  }

  private void writeContentTypes(ZipOutputStream zipOut, int sheetCount) throws IOException {
    StringBuilder sb = new StringBuilder(512);
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
    sb.append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">");
    sb.append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>");
    sb.append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>");
    sb.append("<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml\"/>");
    sb.append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
    sb.append("<Override PartName=\"/xl/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>");
    sb.append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
    for (int s = 0; s < sheetCount; s++) {
      sb.append("<Override PartName=\"/xl/worksheets/sheet").append(s + 1);
      sb.append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
    }
    sb.append("</Types>");
    zipOut.write(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private void writeWorkbookRels(ZipOutputStream zipOut, int sheetCount) throws IOException {
    StringBuilder sb = new StringBuilder(512);
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
    sb.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
    sb.append("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" Target=\"sharedStrings.xml\"/>");
    sb.append("<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
    sb.append("<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme\" Target=\"theme/theme1.xml\"/>");
    for (int s = 0; s < sheetCount; s++) {
      sb.append("<Relationship Id=\"rId").append(s + 4);
      sb.append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet").append(s + 1).append(".xml\"/>");
    }
    sb.append("</Relationships>");
    zipOut.write(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private void writeWorkbookXml(ZipOutputStream zipOut, String[] sheetNames) throws IOException {
    StringBuilder sb = new StringBuilder(256 + sheetNames.length * 64);
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
    sb.append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">");
    sb.append("<sheets>");
    for (int s = 0; s < sheetNames.length; s++) {
      sb.append("<sheet name=\"").append(escapeXml(sheetNames[s]));
      sb.append("\" sheetId=\"").append(s + 1);
      sb.append("\" r:id=\"rId").append(s + 4).append("\"/>");
    }
    sb.append("</sheets>");
    sb.append("</workbook>");
    zipOut.write(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Excel 列序号到列名的转换（0 → A, 25 → Z, 26 → AA）。
   *
   * @param row 行号（0-based）
   * @param col 列号（0-based）
   * @return Excel 列引用（如 A1, B2, AA10）
   */
  private String convertToCellRef(int row, int col) {
    StringBuilder colRef = new StringBuilder(3);
    int c = col;
    while (c >= 0) {
      colRef.insert(0, (char) ('A' + c % 26));
      c = c / 26 - 1;
      if (c < 0) {
        break;
      }
    }
    return colRef.toString() + (row + 1);
  }

  private static String escapeXml(String text) {
    if (text == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '&':
          sb.append("&amp;");
          break;
        case '<':
          sb.append("&lt;");
          break;
        case '>':
          sb.append("&gt;");
          break;
        case '"':
          sb.append("&quot;");
          break;
        case '\'':
          sb.append("&apos;");
          break;
        default:
          sb.append(c);
      }
    }
    return sb.toString();
  }

  /** Sheet 字段元数据 */
  static class SheetFieldMeta {
    Field field;
    String headerName;
    MHFieldAccessor.FieldGetter getter;
    /** 紧凑列索引（写入时由 analyzeFields 按 ColumnOrderResolver 排序顺序分配） */
    int compactIndex;
    Short width;
    /** 公式表达式（来自 @ExcelProperty.formula()），null 表示无公式。 */
    String formula;
  }

  /** 共享字符串表（有序去重） */
  static class SharedStringsTable {
    private static final int INITIAL_CAPACITY = 256;
    private String[] strings = new String[INITIAL_CAPACITY];
    private int count = 0;
    private final HashMap<String, Integer> stringToIndex = new HashMap<>(512);

    int add(String str) {
      if (str == null || str.isEmpty()) {
        return -1;
      }
      if (str.length() > 50) {
        return -1;
      }
      Integer existing = stringToIndex.get(str);
      if (existing != null) {
        return existing;
      }
      if (count >= strings.length) {
        String[] newArr = new String[strings.length * 2];
        System.arraycopy(strings, 0, newArr, 0, strings.length);
        strings = newArr;
      }
      int idx = count++;
      strings[idx] = str;
      stringToIndex.put(str, idx);
      return idx;
    }

    int getCount() {
      return count;
    }

    byte[] buildXml() throws IOException {
      ByteArrayOutputStream baos = new ByteArrayOutputStream(count * 128);
      baos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
          + "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\""
          + count + "\" uniqueCount=\"" + count + "\">").getBytes(StandardCharsets.UTF_8));
      for (int i = 0; i < count; i++) {
        baos.write(("<si><t>" + escapeXml(strings[i]) + "</t></si>").getBytes(StandardCharsets.UTF_8));
      }
      baos.write("</sst>".getBytes(StandardCharsets.UTF_8));
      return baos.toByteArray();
    }
  }
}
