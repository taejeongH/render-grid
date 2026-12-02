"""외부 에셋 없는 작은 Cycles CPU multilayer EXR만 실제 렌더한다."""
import bpy
import json
from pathlib import Path
import sys
sys.path.insert(0,str(Path(__file__).parent))
from exr_measurement import fixture_settings

root = Path(sys.argv[sys.argv.index('--') + 1])
profile=sys.argv[sys.argv.index('--')+2] if len(sys.argv)>sys.argv.index('--')+2 else 'tiny'
settings=fixture_settings(profile);resolution=settings['resolution']
if not (root / '.exr-fixture-owned').is_file(): raise RuntimeError('전용 루트 소유권 표식이 없습니다.')
bpy.ops.wm.read_factory_settings(use_empty=True)
scene=bpy.context.scene
scene.render.engine='CYCLES'; scene.cycles.device='CPU'; scene.cycles.samples=1
scene.cycles.use_adaptive_sampling=False
scene.render.threads_mode='FIXED'; scene.render.threads=1
scene.render.resolution_x=resolution; scene.render.resolution_y=resolution; scene.render.resolution_percentage=100
scene.frame_set(1)
bpy.ops.mesh.primitive_cube_add()
cube=bpy.context.object
material=bpy.data.materials.new('FixtureMaterial'); material.use_nodes=True
cube.data.materials.append(material)
output=material.node_tree.nodes.new('ShaderNodeOutputAOV'); output.name='Energy'
value=material.node_tree.nodes.new('ShaderNodeValue'); value.outputs[0].default_value=0.5
material.node_tree.links.new(value.outputs[0],output.inputs['Value'])
bpy.ops.object.camera_add(location=(4,-4,3))
camera=bpy.context.object
from mathutils import Vector
camera.rotation_euler=(Vector((0,0,0))-camera.location).to_track_quat('-Z','Y').to_euler();scene.camera=camera
bpy.ops.object.light_add(type='AREA',location=(2,-2,4));bpy.context.object.data.energy=500
layer=scene.view_layers[0]; layer.name='Fixture';layer.use_pass_z=True;layer.use_pass_normal=True
aov=layer.aovs.add();aov.name='Energy';aov.type='VALUE'
scene.render.image_settings.media_type='MULTI_LAYER_IMAGE'
scene.render.image_settings.file_format='OPEN_EXR_MULTILAYER'
scene.render.image_settings.color_mode='RGBA';scene.render.image_settings.exr_codec=settings['compression']
records=[]
for depth in settings['depths']:
    scene.render.image_settings.color_depth=depth
    target=root/('fixture-'+depth+'.exr'); scene.render.filepath=str(target)
    bpy.ops.render.render(write_still=True)
    image=bpy.data.images.load(str(target),check_existing=False)
    # 기존 preview.py처럼 Combined를 별도 PNG로 저장해 실제 디코딩을 확인한다.
    scene.render.image_settings.media_type='IMAGE';scene.render.image_settings.file_format='PNG'
    scene.render.image_settings.color_depth='8'
    decoded_path=root/('decoded-'+depth+'.png');image.save_render(str(decoded_path),scene=scene)
    bpy.data.images.remove(image)
    decoded=bpy.data.images.load(str(decoded_path),check_existing=False)
    if tuple(decoded.size)!=(resolution,resolution) or len(decoded.pixels)==0:raise RuntimeError('Combined 재읽기에 실패했습니다.')
    pixel=list(decoded.pixels[:4]);bpy.data.images.remove(decoded)
    scene.render.image_settings.media_type='MULTI_LAYER_IMAGE';scene.render.image_settings.file_format='OPEN_EXR_MULTILAYER'
    records.append({'logicalPath':target.name,'width':resolution,'height':resolution,'frame':1,'requestedDepth':depth,
                    'requestedCompression':settings['compression'],'blenderReopened':True,'decodedCombinedViaPng':True,
                    'allAovPixelsDecoded':False,'decodedPixelFinite':all(__import__('math').isfinite(x) for x in pixel)})
(root/'blender-manifest.json').write_text(json.dumps({'generatorVersion':1 if profile=='tiny' else 2,'profile':profile,'generationKind':'ACTUAL_CYCLES_CPU_RENDER',
    'blenderVersion':bpy.app.version_string,'samples':1,'threads':1,'adaptiveSampling':False,'inputs':records},indent=2),encoding='utf-8')
