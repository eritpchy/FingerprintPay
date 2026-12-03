package com.surcumference.fingerprint.util;


import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.math.BigInteger;

/**
 * Created by Jason on 2017/9/9.
 */

public class StringUtils {

    public static Pattern sNumberPattern = Pattern.compile("(\\d+)");
    private static final Pattern RELEASE_VERSION = Pattern.compile("v?([0-9]+(?:\\.[0-9]+){1,3})(?:[-+ ].*)?");

    /**
     * 判断是否为最新版本方法 将版本号根据.切分为int数组 比较
     *
     * @param localVersion  本地版本号
     * @param onlineVersion 线上版本号
     * @return
     */
    public static boolean isAppNewVersion(String localVersion, String onlineVersion) {
        Integer order = compareAppVersions(onlineVersion, localVersion);
        return order != null && order > 0;
    }

    public static boolean isSameOrOlderAppVersion(String version, String skippedVersion) {
        if (skippedVersion.isEmpty()) return false;
        if (skippedVersion.equals(version)) return true;
        Integer order = compareAppVersions(version, skippedVersion);
        return order != null && order <= 0;
    }

    public static String releaseVersion(String value) {
        if (value == null || value.length() > 128) return "";
        Matcher matcher = RELEASE_VERSION.matcher(value.trim());
        return matcher.matches() ? matcher.group(1) : "";
    }

    private static Integer compareAppVersions(String first, String second) {
        String a = releaseVersion(first), b = releaseVersion(second);
        if (a.isEmpty() || b.isEmpty()) return null;
        String[] left = a.split("\\."), right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            BigInteger l = i < left.length ? new BigInteger(left[i]) : BigInteger.ZERO;
            BigInteger r = i < right.length ? new BigInteger(right[i]) : BigInteger.ZERO;
            int order = l.compareTo(r);
            if (order != 0) return order;
        }
        return 0;
    }

    public static int getNumberFromString(String text) {
        Matcher m = sNumberPattern.matcher(text);
        if (m.find()) {
            return Integer.parseInt(m.group(1));
        } else {
            throw new NumberFormatException();
        }
    }

}
