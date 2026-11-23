import json
import ntpath
import os
from pathlib import Path
import sys

import bpy


# Scene 열거와 에셋 진단만 수행한다. 진단 결과는 렌더 성공이나 Job 입력의 유효성 확정을 뜻하지 않는다.
def analyze(blend_file, project_root):
    try:
        bpy.ops.wm.open_mainfile(filepath=str(blend_file), load_ui=False)
    except RuntimeError as failure:
        # 원본 Blender 오류는 서버 로그용 표준 오류에 남기고 응답에는 고정 코드만 기록한다.
        print(str(failure), file=sys.stderr)
        return {"status": "INVALID_BLEND"}

    scenes = [
        {"name": scene.name, "startFrame": scene.frame_start, "endFrame": scene.frame_end}
        for scene in sorted(bpy.data.scenes, key=lambda scene: scene.name)
    ]
    diagnostics = []
    # Blender가 열거하는 외부 참조만 검사한다. 패킹된 데이터는 외부 파일이 필요하지 않다.
    references = bpy.utils.blend_paths(absolute=False, packed=False)
    resolved = bpy.utils.blend_paths(absolute=True, packed=False)
    for reference, absolute in sorted(set(zip(references, resolved, strict=True))):
        reference = reference.replace("\\", "/")
        if not reference:
            continue
        target = Path(absolute).resolve()
        is_absolute = not reference.startswith("//") and (
            os.path.isabs(reference) or ntpath.isabs(reference) or bool(ntpath.splitdrive(reference)[0])
        )
        if is_absolute or not target.is_relative_to(project_root):
            # 서버 내부의 실제 경로와 프로젝트에 기록된 절대 경로는 응답에 노출하지 않는다.
            diagnostics.append({"code": "ASSET_EXTERNAL", "path": ntpath.basename(reference),
                                "message": "ZIP 내부 상대 경로로 참조해야 하는 에셋입니다."})
        elif "<UDIM>" in reference or "#" in reference or "%" in reference:
            diagnostics.append({"code": "ASSET_CHECK_UNSUPPORTED", "path": reference,
                                "message": "패턴을 사용하는 에셋의 전체 파일 존재 여부는 검사하지 않았습니다."})
        elif not target.is_file():
            diagnostics.append({"code": "ASSET_MISSING", "path": reference,
                                "message": "참조하는 에셋 파일을 ZIP 내부에서 찾을 수 없습니다."})
    return {"status": "SUCCESS", "scenes": scenes, "diagnostics": diagnostics, "blenderVersion": bpy.app.version_string}


arguments = sys.argv[sys.argv.index("--") + 1:]
blend_file, project_root, result_file = map(Path, arguments)
result = analyze(blend_file, project_root.resolve())
result_file.write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
