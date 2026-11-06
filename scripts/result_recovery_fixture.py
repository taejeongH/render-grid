"""#93의 짧은 정확성 검증에만 사용하는 유한 시간 Cycles 입력을 만든다."""

from pathlib import Path
import sys
import bpy


root = Path(sys.argv[sys.argv.index('--') + 1])
root.mkdir(parents=True, exist_ok=True)
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.name = '검증 Scene'
scene.frame_start, scene.frame_end = 1, 2
scene.render.engine = 'CYCLES'
scene.cycles.device = 'CPU'
scene.cycles.seed = 93
scene.render.threads_mode = 'FIXED'
scene.render.threads = 4
scene.render.resolution_x, scene.render.resolution_y = 32, 24
scene.render.resolution_percentage = 100
scene.render.image_settings.media_type = 'IMAGE'
scene.render.image_settings.file_format = 'PNG'
scene.cycles.samples = 4
bpy.ops.mesh.primitive_uv_sphere_add(segments=32, ring_count=16)
bpy.ops.object.camera_add(location=(0, 0, 5))
scene.camera = bpy.context.object
bpy.ops.object.light_add(type='AREA', location=(0, 0, 4))
bpy.context.object.data.energy = 100
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'fast.blend'))

# 중단 관측 시간을 확보하되 정상 완료 시에도 렌더 시간을 제한한다.
scene.render.resolution_x = scene.render.resolution_y = 512
scene.cycles.samples = 1000000
scene.cycles.use_adaptive_sampling = False
scene.cycles.time_limit = 10
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'slow.blend'))
