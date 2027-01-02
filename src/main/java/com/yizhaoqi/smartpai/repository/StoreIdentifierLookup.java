package com.yizhaoqi.smartpai.repository;

/** 门店查询共用的 Spring Data 仓库片段，按列判断是否可以附加索引等值条件。 */
public interface StoreIdentifierLookup {

    boolean supportsIndexedEquality(String column);
}
