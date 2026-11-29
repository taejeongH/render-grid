package io.rendergrid.server.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/** 새 테스트 루트에 증거를 보존하고 공개 자료는 최소 필드로 제한한다. */
final class WorkerS3Evidence {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    static Path applicationRoot(String configured) throws IOException {
        if(configured==null)return Files.createTempDirectory("rendergrid-put-authorization-");
        Path root=Path.of(configured).toAbsolutePath().normalize();
        if(!Files.isDirectory(root) || Files.isSymbolicLink(root))throw new IOException("전용 검증 루트가 유효하지 않습니다.");
        return Files.createTempDirectory(root,"application-");
    }
    static List<Map<String,Object>> attempts(List<Map<String,Object>> rows) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(var row:rows){var allowed=new LinkedHashMap<String,Object>();for(String key:List.of("id","status","failure_reason"))allowed.put(key,row.get(key));result.add(allowed);}
        return result;
    }
    static List<Integer> httpStatuses(Path log) throws IOException {
        List<Integer> codes=new ArrayList<>();var matcher=Pattern.compile("HTTP[^\\r\\n0-9]{0,40}([1-5][0-9]{2})").matcher(new String(Files.readAllBytes(log),StandardCharsets.UTF_8));
        while(matcher.find())codes.add(Integer.parseInt(matcher.group(1)));return codes;
    }
    static List<Map<String,Object>> receiptStages(Path work) throws IOException {
        List<Map<String,Object>> result=new ArrayList<>();Path recovery=work.resolve("result-recovery");
        if(!Files.isDirectory(recovery) || Files.isSymbolicLink(recovery))return result;
        try(var directories=Files.list(recovery)){
            for(Path directory:directories.toList()){
                if(!Files.isDirectory(directory) || Files.isSymbolicLink(directory))continue;
                for(String purpose:List.of("NORMAL","CANDIDATE")){
                    Path file=directory.resolve("s3-transfer-"+purpose+".json");if(!Files.isRegularFile(file) || Files.isSymbolicLink(file))continue;
                    var tree=JSON.readTree(file.toFile());var allowed=new LinkedHashMap<String,Object>();allowed.put("purpose",purpose);
                    for(String key:List.of("stage","exactVersionId","held"))allowed.put(key,tree.path(key).asString());result.add(allowed);
                }
            }
        }return result;
    }
}
