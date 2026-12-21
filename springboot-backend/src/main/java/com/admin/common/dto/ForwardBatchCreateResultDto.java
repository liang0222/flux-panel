package com.admin.common.dto;

import lombok.Data;

@Data
public class ForwardBatchCreateResultDto {
    private final int index;
    private boolean success;
    private String message;
    private String forwardName;

    public ForwardBatchCreateResultDto(int index) {
        this.index = index;
    }
}
