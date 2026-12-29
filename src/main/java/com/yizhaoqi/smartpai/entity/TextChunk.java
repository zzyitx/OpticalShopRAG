package com.yizhaoqi.smartpai.entity;

import lombok.Getter;

// 文件分块内容实体类
@Getter
public class TextChunk {

    private int chunkId;       // 分块序号
    private String content;    // 分块内容
    private Integer pageNumber; // PDF 页码
    private String anchorText; // 页内定位锚点

    public TextChunk(int chunkId, String content, Integer pageNumber, String anchorText) {
        this.chunkId = chunkId;
        this.content = content;
        this.pageNumber = pageNumber;
        this.anchorText = anchorText;
    }
}
