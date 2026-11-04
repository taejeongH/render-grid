package io.rendergrid.worker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class BlenderExecutable {
    private BlenderExecutable() {}

    /**
     * 명시한 실행 경로 또는 PATH와 PATHEXT에서 실행 가능한 Blender 후보가 있는지 검사한다.
     * 실제 Blender의 기동 성공 여부는 이후 프로세스 실행에서 확인한다.
     */
    static boolean isAvailable(String executable) {
        Path path = Path.of(executable);
        if (path.isAbsolute() || path.getParent() != null) return Files.isRegularFile(path) && Files.isExecutable(path);
        List<String> extensions = new ArrayList<>(List.of(""));
        String pathExt = System.getenv("PATHEXT");
        if (pathExt != null) extensions.addAll(Arrays.asList(pathExt.split(";")));
        String searchPath = System.getenv("PATH");
        if (searchPath == null) return false;
        for (String directory : searchPath.split(Pattern.quote(System.getProperty("path.separator")))) {
            for (String extension : extensions) {
                Path candidate = Path.of(directory).resolve(executable + extension);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return true;
            }
        }
        return false;
    }
}
