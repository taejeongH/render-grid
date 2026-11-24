"""#128의 소형 정상·중단 관측용 Scene만 생성하며 운영 렌더 설정은 변경하지 않는다."""
from pathlib import Path
import sys
import bpy

root = Path(sys.argv[sys.argv.index('--') + 1]); root.mkdir(parents=True, exist_ok=True)
bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene; scene.name = 'Fast PNG'
scene.frame_start = -1; scene.frame_end = 2
scene.render.engine = 'CYCLES'; scene.cycles.device = 'CPU'
scene.render.threads_mode = 'FIXED'; scene.render.threads = 1
scene.render.resolution_x = 32; scene.render.resolution_y = 24; scene.render.resolution_percentage = 100
scene.render.image_settings.file_format = 'PNG'; scene.cycles.samples = 4
scene.cycles.use_adaptive_sampling = False; scene.cycles.seed = 128
bpy.ops.mesh.primitive_uv_sphere_add(segments=16, ring_count=8)
bpy.ops.object.camera_add(location=(0, 0, 5)); scene.camera = bpy.context.object
bpy.ops.object.light_add(type='AREA', location=(0, 0, 4)); bpy.context.object.data.energy = 100
exr = scene.copy(); exr.use_fake_user = True; exr.name = 'Fast EXR'; exr.render.image_settings.file_format = 'OPEN_EXR'
slow = scene.copy(); slow.use_fake_user = True; slow.name = 'Slow PNG'; slow.render.resolution_x = slow.render.resolution_y = 128
slow.cycles.samples = 1000000; slow.cycles.time_limit = 8
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'verification.blend'))

# 복사한 Scene이 실제 저장 파일에서도 남아 있는지 확인한 후에만 입력 준비를 완료한다.
bpy.ops.wm.open_mainfile(filepath=str(root / 'verification.blend'))
expected = {'Fast PNG', 'Fast EXR', 'Slow PNG'}
if set(bpy.data.scenes.keys()) != expected:
    raise RuntimeError('저장 후 다시 읽은 fixture의 Scene 목록이 다릅니다.')
