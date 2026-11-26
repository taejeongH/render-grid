"""새 Blender 이미지 저장 입력을 만든다. Cycles 렌더나 기존 사용자 파일을 사용하지 않는다."""

import array
import hashlib
import json
from pathlib import Path
import random
import sys

import bpy


root = Path(sys.argv[sys.argv.index("--") + 1])
if not (root / ".issue134-owned").is_file():
    raise RuntimeError("전용 입력 루트 소유권 표식이 없습니다.")
directory = root / "inputs"
directory.mkdir()
scene = bpy.context.scene
manifest = {"generator": "BLENDER_IMAGE_SAVE_NOT_CYCLES_RENDER", "blenderVersion": bpy.app.version_string, "inputs": []}
for label, size in (("small", 256), ("medium", 1024)):
    random_source = random.Random(134 + size)
    image = bpy.data.images.new(label, width=size, height=size, alpha=True, float_buffer=True)
    pixels = array.array("f")
    for _ in range(size * size):
        pixels.extend((random_source.random(), random_source.random(), random_source.random(), 1.0))
    image.pixels.foreach_set(pixels)
    del pixels
    for extension, file_format, depth in (("png", "PNG", "8"), ("exr", "OPEN_EXR", "32")):
        # PNG는 2048 정사각으로 확대해 약12MiB, EXR는 1024 원본으로 약16MiB를 측정한다.
        # 보간된 PNG는 랜덤 원본보다 압축률이 좋을 수 있으므로 실제 파일 크기만 사용한다.
        if label == "medium" and extension == "png":
            image.scale(2048, 2048)
        elif label == "medium" and extension == "exr":
            image.scale(size, size)
        scene.render.image_settings.file_format = file_format
        scene.render.image_settings.color_mode = "RGBA"
        scene.render.image_settings.color_depth = depth
        scene.render.image_settings.exr_codec = "NONE"
        path = directory / f"{label}.{extension}"
        image.save_render(str(path), scene=scene)
        decoded = bpy.data.images.load(str(path), check_existing=False)
        width, height = tuple(image.size)
        if tuple(decoded.size) != (width, height) or len(decoded.pixels) != width * height * 4:
            raise AssertionError("저장된 이미지의 재읽기에 실패했습니다.")
        # 실제 픽셀 접근으로 지연 디코딩을 수행한다. 색변환 때문에 PNG와 EXR 픽셀 동일성은 주장하지 않는다.
        if not all(0 <= decoded.pixels[index] <= 1.01 for index in range(3)):
            raise AssertionError("재읽은 픽셀 범위가 유효하지 않습니다.")
        bpy.data.images.remove(decoded)
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(65536), b""):
                digest.update(chunk)
        manifest["inputs"].append({"name": path.name, "bytes": path.stat().st_size, "sha256": digest.hexdigest(),
                                   "width": width, "height": height, "decodedByBlender": True})
    bpy.data.images.remove(image)
(root / "input-manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
