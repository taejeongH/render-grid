package io.rendergrid.server.integration;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/** 종료된 렌더와 Worker 콘솔 보조 프로세스를 구분하는 테스트 전용 종료 gate다. */
final class WorkerRestartSafety {
    record Child(long pid,Instant startedAt,String image) {}
    static boolean allowed(boolean renderStopped,boolean serverStopped,List<Child> children){
        if(!renderStopped || !serverStopped)return false;
        return children.stream().allMatch(child->child.startedAt()!=null && child.image()!=null
                && List.of("conhost.exe","openconsole.exe").contains(child.image().toLowerCase(Locale.ROOT)));
    }
    static List<Child> liveChildren(Process worker){
        try(var handles=worker.descendants()){
            return handles.filter(ProcessHandle::isAlive).map(handle->{
                var info=handle.info();String image=info.command().map(command->Path.of(command).getFileName().toString()).orElse(null);
                return new Child(handle.pid(),info.startInstant().orElse(null),image);
            }).filter(child->ProcessHandle.of(child.pid()).map(ProcessHandle::isAlive).orElse(false)).toList();
        }
    }
    static boolean renderStopped(long pid,Instant startedAt){
        if(pid<1 || startedAt==null)return false;
        var handle=ProcessHandle.of(pid).orElse(null);if(handle==null || !handle.isAlive())return true;
        var actual=handle.info().startInstant().orElse(null);return actual!=null && !actual.equals(startedAt);
    }
}
