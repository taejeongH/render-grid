from pathlib import Path
import sys

import bpy


root = Path(sys.argv[sys.argv.index("--") + 1])
scene = bpy.context.scene
scene.render.engine = "CYCLES"
scene.cycles.device = "CPU"
scene.cycles.samples = 1
scene.render.resolution_x = 16
scene.render.resolution_y = 300
scene.render.resolution_percentage = 100
scene.view_layers[0].aovs.add().name = "UserAOV"

# 실제 렌더링 결과로 PNG와 단일·다중 파트 EXR 및 압축 방식을 검증한다.
for file_format in ("PNG", "OPEN_EXR", "OPEN_EXR_MULTILAYER"):
    scene.render.image_settings.media_type = "MULTI_LAYER_IMAGE" if file_format == "OPEN_EXR_MULTILAYER" else "IMAGE"
    scene.render.image_settings.file_format = file_format
    codecs = ("ZIP", "PIZ", "DWAA", "DWAB", "NONE", "RLE", "ZIPS", "PXR24", "HTJ2K") if file_format != "PNG" else ("PNG",)
    for codec in codecs:
        if file_format != "PNG":
            scene.render.image_settings.exr_codec = codec
        extension = "png" if file_format == "PNG" else "exr"
        scene.render.filepath = str(root / f"{file_format}-{codec}.{extension}")
        bpy.ops.render.render(write_still=True)
