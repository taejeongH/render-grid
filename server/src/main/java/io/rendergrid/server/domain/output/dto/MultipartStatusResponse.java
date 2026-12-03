package io.rendergrid.server.domain.output.dto;

/** 정확한 요청 결합과 영속 검증 근거만 반환하며 URL을 발급하지 않는다. */
public record MultipartStatusResponse(MultipartStatusRequest binding,MultipartTransferResponse verification) {}
