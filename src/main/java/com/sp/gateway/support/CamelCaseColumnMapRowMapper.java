package com.sp.gateway.support;

import org.springframework.jdbc.core.ColumnMapRowMapper;

import java.util.Locale;

/**
 * 游标结果行映射器：把 Oracle 列名转换为小驼峰。
 *
 * 示例：
 *   DEPT_CODE  -> deptCode
 *   ORDER_ID   -> orderId
 *   ID         -> id
 *   dept_code  -> deptCode
 *
 * 说明：
 * - Oracle 未加引号的列名/别名默认大写，因此下划线是恢复单词边界的主要依据；
 * - 无下划线且全大写的名称只能整体小写（如 DEPTCODE -> deptcode），
 *   无法推断原始单词边界；
 * - 已包含驼峰的名称保留内部大写，仅将首字母小写。
 */
public class CamelCaseColumnMapRowMapper extends ColumnMapRowMapper {

    @Override
    protected String getColumnKey(String columnName) {
        return toLowerCamel(columnName);
    }

    /**
     * 将列名转换为小驼峰。下划线作为单词分隔符。
     */
    public static String toLowerCamel(String name) {
        if (name == null) {
            return null;
        }
        String s = name.trim();
        if (s.isEmpty()) {
            return s;
        }

        if (s.indexOf('_') < 0) {
            // 无下划线：全大写则整体小写；否则保留已有驼峰，仅首字母小写
            if (isAllUpperCase(s)) {
                return s.toLowerCase(Locale.ROOT);
            }
            return Character.toLowerCase(s.charAt(0)) + s.substring(1);
        }

        StringBuilder sb = new StringBuilder(s.length());
        boolean upperNext = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_') {
                // 跳过连续/首尾下划线，并让下一个字母大写
                upperNext = sb.length() > 0;
                continue;
            }
            if (sb.length() == 0) {
                sb.append(Character.toLowerCase(c));
            } else if (upperNext) {
                if (Character.isLetter(c)) {
                    sb.append(Character.toUpperCase(c));
                    upperNext = false;
                } else {
                    // 数字等非字母先原样保留，继续等待下一个字母
                    sb.append(c);
                }
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static boolean isAllUpperCase(String s) {
        boolean hasLetter = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                hasLetter = true;
                if (!Character.isUpperCase(c)) {
                    return false;
                }
            }
        }
        return hasLetter;
    }
}
