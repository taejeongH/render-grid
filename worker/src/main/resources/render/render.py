import json
import ntpath
import os
from pathlib import Path
import sys
import traceback
import time

import bpy


def performance_event(event):
    # TEST 실행에서만 시각을 남기며 렌더 입력과 설정은 변경하지 않는다.
    if os.environ.get("RENDERGRID_TEST_PERFORMANCE") == "true":
        print("RG_PERF " + json.dumps({"event": event, "epochNanos": time.time_ns(), "nano": time.monotonic_ns()}), flush=True)


class RenderInputError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


# 할당받은 Scene과 프레임만 CPU로 실행하며 입력 오류를 재시도 분류에 사용할 진단 코드로 구분한다.
def render(blend_file, project_root, scene_name, frame, output_root):
    performance_event("blend_load_begin")
    bpy.ops.wm.open_mainfile(filepath=str(blend_file), load_ui=False)
    performance_event("blend_load_end")
    scene = bpy.data.scenes.get(scene_name)
    if scene is None:
        raise RenderInputError("SCENE_NOT_FOUND", "선택한 Scene이 없습니다.")
    if (getattr(scene.render.image_settings, "media_type", "IMAGE") == "VIDEO"
            or scene.render.image_settings.file_format not in {"PNG", "OPEN_EXR", "OPEN_EXR_MULTILAYER"}):
        raise RenderInputError("OUTPUT_FORMAT_UNSUPPORTED", "PNG 또는 EXR 기본 Render Output만 지원합니다.")
    # 패킹되지 않은 외부 참조를 가능한 범위에서 검사한다. 패턴 전체의 유효성은 보장하지 않는다.
    for reference, absolute in zip(bpy.utils.blend_paths(absolute=False, packed=False),
                                   bpy.utils.blend_paths(absolute=True, packed=False), strict=True):
        if not reference:
            continue
        target = Path(absolute).resolve()
        external = not reference.startswith("//") and (os.path.isabs(reference) or ntpath.isabs(reference)
                                                       or bool(ntpath.splitdrive(reference)[0]))
        if external or not target.is_relative_to(project_root):
            raise RenderInputError("ASSET_EXTERNAL", "ZIP 외부 에셋은 지원하지 않습니다: " + reference)
        if any(pattern in reference for pattern in ("<UDIM>", "#", "%")):
            print("에셋 패턴 전체 검사를 지원하지 않습니다: " + reference, flush=True)
        elif not target.is_file():
            raise RenderInputError("ASSET_MISSING", "참조하는 에셋이 없습니다: " + reference)
    # 별도 File Output을 억제하되 Scene의 카메라·해상도·샘플·채널 설정은 유지한다.
    for node_group in bpy.data.node_groups:
        if node_group.bl_idname == "CompositorNodeTree":
            for node in node_group.nodes:
                if node.bl_idname == "CompositorNodeOutputFile":
                    node.mute = True
    for candidate in bpy.data.scenes:
        node_tree = getattr(candidate, "node_tree", None)
        if node_tree:
            for node in node_tree.nodes:
                if node.bl_idname == "CompositorNodeOutputFile":
                    node.mute = True
    scene.render.engine = "CYCLES"
    scene.cycles.device = "CPU"
    scene.frame_set(frame)
    scene.render.filepath = str(output_root / "result")
    scene.render.use_file_extension = True
    print("RenderGrid: CYCLES CPU, Scene=" + scene.name + ", frame=" + str(frame), flush=True)
    performance_event("render_begin")
    bpy.ops.render.render(write_still=True, scene=scene.name)
    performance_event("render_end")
    return {"failureReason": None, "errorMessage": None, "fileFormat": scene.render.image_settings.file_format,
            "frame": scene.frame_current, "camera": scene.camera.name if scene.camera else None,
            "resolutionX": scene.render.resolution_x, "resolutionY": scene.render.resolution_y,
            "resolutionPercentage": scene.render.resolution_percentage, "samples": scene.cycles.samples,
            "engine": scene.render.engine, "device": scene.cycles.device}


# 진단 JSON과 원본 스택 로그를 함께 남기고 실패는 다시 발생시켜 Java가 프로세스 종료 코드도 관측하게 한다.
arguments = sys.argv[sys.argv.index("--") + 1:]
blend, root, scene_name, frame, output, report = arguments
try:
    result = render(Path(blend), Path(root).resolve(), scene_name, int(frame), Path(output))
except Exception as failure:
    traceback.print_exc()
    result = {"failureReason": failure.code if isinstance(failure, RenderInputError) else "RENDER_ERROR",
              "errorMessage": str(failure)[:16384]}
    Path(report).write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
    raise
Path(report).write_text(json.dumps(result, ensure_ascii=False), encoding="utf-8")
