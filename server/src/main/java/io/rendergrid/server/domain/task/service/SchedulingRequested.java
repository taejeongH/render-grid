package io.rendergrid.server.domain.task.service;

/** DB 상태를 다시 확인할 계기다. 이벤트 자체에 작업이나 실행 권한을 저장하지 않는다. */
public record SchedulingRequested() {}
