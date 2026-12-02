package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Public attachment metadata; neither paths nor image bytes enter a saved turn. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CodingImageRef(String id, String name, String mime, int width, int height,
        int estimatedVisionTokens, String createdAt, String mode) {
    public CodingImageRef withMode(String mode) {
        return new CodingImageRef(id, name, mime, width, height, estimatedVisionTokens, createdAt, mode);
    }
}
