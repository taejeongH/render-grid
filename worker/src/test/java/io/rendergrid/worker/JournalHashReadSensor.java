package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** TEST JFR의 자기 파일 read만 집계한다. 경로·스택 원문은 공개 결과에 넣지 않는다. */
final class JournalHashReadSensor implements AutoCloseable {
    @Name("rendergrid.HashCostPhase") static final class PhaseEvent extends Event {String phase;}
    private record Window(Instant start,Instant end,long threadId){}
    private final Recording recording=new Recording();
    private final Map<String,Object> diagnostics=new LinkedHashMap<>();
    private final Map<String,Window> windows=new LinkedHashMap<>();
    JournalHashReadSensor(){recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withStackTrace();recording.enable(PhaseEvent.class).withThreshold(Duration.ZERO);recording.setToDisk(false);recording.start();}
    List<Map<String,Object>> finish(Path recordingPath,Path ownedFile,List<MultipartJournalHashCostProbe.Phase> phases)throws Exception{
        // 메모리 recording은 stop 뒤 데이터가 폐기되므로 실행 중 snapshot을 먼저 저장한다.
        recording.dump(recordingPath);recording.stop();
        try(var file=new RecordingFile(recordingPath)){
            while(file.hasMoreEvents()){
                var event=file.readEvent();if(!event.getEventType().getName().equals("rendergrid.HashCostPhase"))continue;
                if(event.getThread()==null||windows.put(event.getString("phase"),new Window(event.getStartTime(),event.getEndTime(),event.getThread().getJavaThreadId()))!=null)throw new IOException("JFR 단계 경계가 없거나 중복입니다.");
            }
        }
        if(phases.stream().anyMatch(p->!windows.containsKey(p.name)))throw new IOException("JFR 단계 경계를 모두 관측하지 못했습니다.");
        diagnose(recordingPath,ownedFile,phases);var rows=new ArrayList<Map<String,Object>>();
        for(var phase:phases){
            for(String scope:List.of("JOURNAL_HASH","PART_RANGE_HASH","FORMAT_STRUCTURE","OTHER")){
                long events=0,bytes=0,eof=0;double millis=0;
                try(var file=new RecordingFile(recordingPath)){
                    while(file.hasMoreEvents()){
                        RecordedEvent event=file.readEvent();
                        if(!event.getEventType().getName().equals("jdk.FileRead")||!sameFile(event,ownedFile)
                            ||!inWindow(event,phase.name)||!scope.equals(scope(event)))continue;
                        events++;bytes+=Math.max(0,event.getLong("bytesRead"));millis+=event.getDuration().toNanos()/1e6;
                        if(event.hasField("endOfFile")&&event.getBoolean("endOfFile"))eof++;
                    }
                }
                var row=new LinkedHashMap<String,Object>();row.put("phase",phase.name);row.put("scope",scope);row.put("fileReadEvents",events);row.put("readBytes",bytes);
                row.put("readDurationMs",millis);row.put("endOfFileEvents",eof);rows.add(row);
            }
        }
        return rows;
    }
    Map<String,Object> diagnostics(){return Map.copyOf(diagnostics);}
    private void diagnose(Path recordingPath,Path ownedFile,List<MultipartJournalHashCostProbe.Phase> phases)throws Exception{
        var counts=new LinkedHashMap<String,Long>();
        for(String key:List.of("allFileReadEvents","allFileReadBytes","pathMatches","pathReadBytes","basenameMatches","instantPhaseMatches","phaseMatches","phaseReadBytes","hashStackMatches","hashStackReadBytes","journalTypeStackMatches","pathEventsWithoutStack"))counts.put(key,0L);
        try(var file=new RecordingFile(recordingPath)){
            while(file.hasMoreEvents()){
                var event=file.readEvent();if(!event.getEventType().getName().equals("jdk.FileRead"))continue;
                long bytes=Math.max(0,event.getLong("bytesRead"));counts.merge("allFileReadEvents",1L,Long::sum);counts.merge("allFileReadBytes",bytes,Long::sum);
                String path=event.getString("path");if(path!=null&&Path.of(path).getFileName().equals(ownedFile.getFileName()))counts.merge("basenameMatches",1L,Long::sum);
                if(!sameFile(event,ownedFile))continue;counts.merge("pathMatches",1L,Long::sum);counts.merge("pathReadBytes",bytes,Long::sum);
                if(event.getStackTrace()==null)counts.merge("pathEventsWithoutStack",1L,Long::sum);
                else if(event.getStackTrace().getFrames().stream().anyMatch(f->f.getMethod().getType().getName().equals(ResultJournal.class.getName())))counts.merge("journalTypeStackMatches",1L,Long::sum);
                if(phases.stream().anyMatch(p->!event.getStartTime().isBefore(p.started)&&!event.getStartTime().isAfter(p.ended)))counts.merge("instantPhaseMatches",1L,Long::sum);
                if(phases.stream().noneMatch(p->inWindow(event,p.name)))continue;
                counts.merge("phaseMatches",1L,Long::sum);counts.merge("phaseReadBytes",bytes,Long::sum);
                if(scope(event).equals("JOURNAL_HASH")){counts.merge("hashStackMatches",1L,Long::sum);counts.merge("hashStackReadBytes",bytes,Long::sum);}
            }
        }
        diagnostics.put("filters",counts);diagnostics.put("fileReadEnabled",recording.getSettings().get("jdk.FileRead#enabled"));
        diagnostics.put("threshold",recording.getSettings().get("jdk.FileRead#threshold"));diagnostics.put("stackTrace",recording.getSettings().get("jdk.FileRead#stackTrace"));diagnostics.put("toDisk",recording.isToDisk());
    }
    private boolean inWindow(RecordedEvent event,String phase){var window=windows.get(phase);return window!=null&&event.getThread()!=null&&event.getThread().getJavaThreadId()==window.threadId()
        &&!event.getStartTime().isBefore(window.start())&&!event.getStartTime().isAfter(window.end());}
    private static boolean sameFile(RecordedEvent event,Path ownedFile){
        String path=event.getString("path");return path!=null&&Path.of(path).toAbsolutePath().normalize().equals(ownedFile.toAbsolutePath().normalize());
    }
    private static String scope(RecordedEvent event){
        if(event.getStackTrace()==null)return "OTHER";
        var frames=event.getStackTrace().getFrames();
        if(frames.stream().anyMatch(f->f.getMethod().getType().getName().equals(ResultJournal.class.getName())&&f.getMethod().getName().equals("hash")))return "JOURNAL_HASH";
        if(frames.stream().anyMatch(f->f.getMethod().getType().getName().equals(MultipartReceipt.class.getName())&&f.getMethod().getName().equals("prepare")))return "PART_RANGE_HASH";
        if(frames.stream().anyMatch(f->f.getMethod().getType().getName().equals("io.rendergrid.validation.OutputFileValidator")))return "FORMAT_STRUCTURE";
        return "OTHER";
    }
    @Override public void close(){recording.close();}
}
