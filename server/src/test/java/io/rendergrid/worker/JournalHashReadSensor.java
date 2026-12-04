package io.rendergrid.worker;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** TEST JFR의 자기 파일 read만 집계한다. 경로·스택 원문은 공개 결과에 넣지 않는다. */
final class JournalHashReadSensor implements AutoCloseable {
    private final Recording recording=new Recording();
    JournalHashReadSensor(){recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withStackTrace();recording.setToDisk(false);recording.start();}
    List<Map<String,Object>> finish(Path recordingPath,Path ownedFile,List<MultipartJournalHashCostProbe.Phase> phases)throws Exception{
        // 메모리 recording은 stop 뒤 데이터가 폐기되므로 실행 중 snapshot을 먼저 저장한다.
        recording.dump(recordingPath);recording.stop();var rows=new ArrayList<Map<String,Object>>();
        for(var phase:phases){
            for(String scope:List.of("JOURNAL_HASH","PART_RANGE_HASH","FORMAT_STRUCTURE","OTHER")){
                long events=0,bytes=0,eof=0;double millis=0;
                try(var file=new RecordingFile(recordingPath)){
                    while(file.hasMoreEvents()){
                        RecordedEvent event=file.readEvent();
                        if(!event.getEventType().getName().equals("jdk.FileRead")||!sameFile(event,ownedFile)
                            ||event.getStartTime().isBefore(phase.started)||event.getStartTime().isAfter(phase.ended)||!scope.equals(scope(event)))continue;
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
