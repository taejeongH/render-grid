package io.rendergrid.server.integration;

/** 서버·저널·OS를 함께 검사하는 테스트 gate다. Cycles 내부 계산 진행을 완전히 증명하지 않는다. */
final class CandidateRenderEvidence {
    record State(String attemptStatus, boolean started, boolean finished, boolean stopped,
                 String journalPhase, boolean sameLiveProcess, boolean executionResult,
                 boolean terminalTask, boolean committedOutput) {}

    static boolean active(State state) {
        return "RUNNING".equals(state.attemptStatus()) && state.started() && !state.finished()
                && !state.stopped() && "RENDERING".equals(state.journalPhase()) && state.sameLiveProcess()
                && !state.executionResult() && !state.terminalTask() && !state.committedOutput();
    }
}
