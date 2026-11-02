from pathlib import Path
import sys

import bpy


root = Path(sys.argv[sys.argv.index("--") + 1])
files = root / "files"
scenes = files / "장면 폴더"
textures = files / "textures"
scenes.mkdir(parents=True)
textures.mkdir()

# 외부 도구 없이 실제 Blender가 읽을 수 있는 PNG와 다중 Scene 파일을 생성한다.
bpy.ops.wm.read_factory_settings(use_empty=True)
image = bpy.data.images.new("원본", width=2, height=2)
image.filepath_raw = str(textures / "present.png")
image.file_format = "PNG"
image.save()
bpy.data.images.remove(image)
(root / "outside.png").write_bytes((textures / "present.png").read_bytes())

for name, path, packed in [
    ("정상 에셋", "//../textures/present.png", False),
    ("누락 에셋", "//../textures/missing.png", False),
    ("외부 절대 경로", str(root / "outside.png"), False),
    ("외부 상대 경로", "//../../outside.png", False),
    ("패킹 에셋", "//../textures/packed-missing.png", True),
]:
    image = bpy.data.images.load(str(textures / "present.png"), check_existing=False)
    image.name = name
    image.use_fake_user = True
    if packed:
        image.pack()
    image.filepath = path

first = bpy.data.scenes.new("제품 Scene")
first.frame_start = 1
first.frame_end = 120
second = bpy.data.scenes.new("미리보기 Scene")
second.frame_start = 5
second.frame_end = 30
bpy.ops.wm.save_as_mainfile(filepath=str(scenes / "main.blend"), relative_remap=False)

bpy.ops.wm.read_factory_settings(use_empty=True)
other = bpy.data.scenes.new("다른 파일 Scene")
other.frame_start = 10
other.frame_end = 45
bpy.ops.wm.save_as_mainfile(filepath=str(files / "other.blend"), relative_remap=False)
(files / "invalid.blend").write_text("잘못된 Blender 파일", encoding="utf-8")
