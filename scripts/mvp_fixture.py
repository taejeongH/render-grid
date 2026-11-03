"""실제 Blender로 MVP 종단 검증용 다중 Scene·상대 텍스처 프로젝트를 만든다."""

from pathlib import Path
import sys
import bpy

root = Path(sys.argv[sys.argv.index('--') + 1])
root.mkdir(parents=True, exist_ok=True)
bpy.ops.wm.read_factory_settings(use_empty=True)
for brush in list(bpy.data.brushes):
    bpy.data.brushes.remove(brush)
for library in list(bpy.data.libraries):
    bpy.data.libraries.remove(library)
scene = bpy.context.scene
scene.name = '선택 Scene'
scene.frame_start, scene.frame_end = 1, 2
scene.render.engine = 'CYCLES'
scene.cycles.samples = 4
scene.cycles.device = 'CPU'
scene.render.resolution_x, scene.render.resolution_y = 32, 24
scene.render.resolution_percentage = 100
bpy.ops.mesh.primitive_cube_add()
cube = bpy.context.object
material = bpy.data.materials.new('상대 텍스처와 AOV')
material.use_nodes = True
image = bpy.data.images.new('검증 텍스처', width=2, height=2)
image.generated_color = (0.2, 0.6, 0.8, 1)
image.filepath_raw = str(root / 'texture.png')
image.file_format = 'PNG'
image.save()
image.filepath = '//texture.png'
texture = material.node_tree.nodes.new('ShaderNodeTexImage')
texture.image = image
material.node_tree.links.new(texture.outputs['Color'], material.node_tree.nodes.get('Principled BSDF').inputs['Base Color'])
aov = material.node_tree.nodes.new('ShaderNodeOutputAOV')
aov.aov_name = 'UserAOV'
aov.inputs['Color'].default_value = (0.25, 0.5, 0.75, 1)
scene.view_layers[0].aovs.add().name = 'UserAOV'
cube.data.materials.append(material)
bpy.ops.object.camera_add(location=(0, 0, 5))
scene.camera = bpy.context.object
bpy.ops.object.light_add(type='AREA', location=(0, 0, 4))
bpy.context.object.data.energy = 100
other = bpy.data.scenes.new('다른 Scene')
other.frame_start, other.frame_end = 3, 5
# 같은 Scene을 여러 출력 형식으로 저장해 원본 보존과 다중 레이어 AOV를 비교할 입력을 만든다.
for name, output_format in [('png', 'PNG'), ('exr', 'OPEN_EXR'), ('multilayer', 'OPEN_EXR_MULTILAYER')]:
    scene.render.image_settings.media_type = 'MULTI_LAYER_IMAGE' if name == 'multilayer' else 'IMAGE'
    scene.render.image_settings.file_format = output_format
    bpy.ops.wm.save_as_mainfile(filepath=str(root / (name + '.blend')))
scene.render.image_settings.media_type = 'IMAGE'
scene.render.image_settings.file_format = 'PNG'
# 누락 에셋·렌더 실패·장시간 취소는 별도 파일로 저장해 정상 입력과 실패 실험을 분리한다.
image.filepath = '//missing.png'
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'missing.blend'))
image.filepath = '//texture.png'
scene.camera = None
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'failure.blend'))
scene.camera = bpy.data.objects.get('Camera')
scene.render.resolution_x = scene.render.resolution_y = 512
scene.cycles.samples = 1000000
scene.cycles.use_adaptive_sampling = False
bpy.ops.wm.save_as_mainfile(filepath=str(root / 'slow.blend'))
