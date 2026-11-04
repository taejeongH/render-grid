import bpy
import sys

# 원본은 읽기만 하고 별도 PNG에 표시용 색상 변환을 적용한다.
source, target = sys.argv[sys.argv.index("--") + 1:]
scene = bpy.context.scene
scene.display_settings.display_device = "sRGB"
scene.view_settings.view_transform = "Standard"
scene.view_settings.look = "None"
scene.view_settings.exposure = 0
scene.view_settings.gamma = 1
scene.render.image_settings.file_format = "PNG"
scene.render.image_settings.media_type = "IMAGE"
scene.render.image_settings.color_mode = "RGBA"
scene.render.image_settings.color_depth = "8"
# 표시용 변환은 원본 EXR의 저장이나 AOV 변경을 하지 않고 새 PNG만 생성한다.
image = bpy.data.images.load(source, check_existing=False)
# 다중 레이어는 size가 0이어도 기본 Combined 버퍼를 저장할 수 있다.
image.save_render(target, scene=scene)
