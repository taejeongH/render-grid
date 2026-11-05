"""승인된 #85 입력을 한 번 생성하며 제품 렌더링 코드는 변경하지 않는다."""

import json
from pathlib import Path
import sys

import bpy


def settings(scene):
    return {
        'scene': scene.name, 'frames': [scene.frame_start, scene.frame_end],
        'resolution': [scene.render.resolution_x, scene.render.resolution_y],
        'percentage': scene.render.resolution_percentage, 'samples': scene.cycles.samples,
        'adaptive': scene.cycles.use_adaptive_sampling, 'denoising': scene.cycles.use_denoising,
        'seed': scene.cycles.seed, 'animated_seed': scene.cycles.use_animated_seed,
        'threads_mode': scene.render.threads_mode, 'threads': scene.render.threads,
        'engine': scene.render.engine, 'device': scene.cycles.device,
        'format': scene.render.image_settings.file_format,
        'color_mode': scene.render.image_settings.color_mode,
        'color_depth': scene.render.image_settings.color_depth,
        'camera': scene.camera.name if scene.camera else None,
    }


def main():
    root = Path(sys.argv[sys.argv.index('--') + 1])
    arguments = sys.argv[sys.argv.index('--') + 1:]
    profile = json.loads(Path(arguments[1]).read_text(encoding='utf-8')) if len(arguments) > 1 else {
        'frames': 8, 'samples': 2048, 'resolution': 256, 'threads': 3}
    root.mkdir(parents=True, exist_ok=False)
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.name = '선택 Scene'
    scene.frame_start, scene.frame_end = 1, profile['frames']
    scene.render.engine = 'CYCLES'
    scene.cycles.device = 'CPU'
    scene.cycles.samples = profile['samples']
    scene.cycles.use_adaptive_sampling = False
    scene.cycles.use_denoising = False
    scene.cycles.seed = 0
    scene.cycles.use_animated_seed = False
    scene.render.resolution_x = scene.render.resolution_y = profile['resolution']
    scene.render.resolution_percentage = 100
    scene.render.threads_mode, scene.render.threads = 'FIXED', profile['threads']
    scene.render.image_settings.file_format = 'PNG'
    scene.render.image_settings.color_mode = 'RGBA'
    scene.render.image_settings.color_depth = '8'
    bpy.ops.mesh.primitive_cube_add()
    cube = bpy.context.object
    material = bpy.data.materials.new('상대 텍스처')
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
    cube.data.materials.append(material)
    bpy.ops.object.camera_add(location=(0, 0, 5))
    scene.camera = bpy.context.object
    bpy.ops.object.light_add(type='AREA', location=(0, 0, 4))
    bpy.context.object.data.energy = 100
    bpy.ops.wm.save_as_mainfile(filepath=str(root / 'measurement.blend'))
    # 저장 후 다시 열어 입력에 실제로 보존된 설정을 별도 진단으로 남긴다.
    bpy.ops.wm.open_mainfile(filepath=str(root / 'measurement.blend'), load_ui=False)
    (root / 'settings.json').write_text(json.dumps(settings(bpy.data.scenes['선택 Scene']), ensure_ascii=False, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
