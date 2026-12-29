package com.yizhaoqi.smartpai.utils;

import java.text.DecimalFormat;

public class PriceUtil {

    /**
     * 分的价格转元
     *
     */
    public static String toYuanPrice(Long price) {
        if (price == null) {
            return null;
        }
        DecimalFormat df1 = new DecimalFormat("0.00");
        String ans = df1.format(price / 100f);
        if (price % 100 == 0) {
            // 整元时，移除后面的小数
            return ans.substring(0, ans.length() - 3);
        } else if (price % 10 == 0) {
            return ans.substring(0, ans.length() - 1);
        }
        return ans;
    }

}