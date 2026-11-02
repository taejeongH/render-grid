from pathlib import Path
import sys
import bpy

root = Path(sys.argv[sys.argv.index("--") + 1])
bpy.ops.wm.read_factory_settings(use_empty=True)
# 기본 브러시 라이브러리는 테스트 프로젝트 에셋에 포함하지 않는다.
for brush in list(bpy.data.brushes):
    bpy.data.brushes.remove(brush)
for library in list(bpy.data.libraries):
    bpy.data.libraries.remove(library)
scene = bpy.context.scene
bpy.ops.mesh.primitive_cube_add()
cube = bpy.context.object
material = bpy.data.materials.new("AOV 재질")
material.use_nodes = True
aov_output = material.node_tree.nodes.new("ShaderNodeOutputAOV")
aov_output.aov_name = "UserAOV"
aov_output.inputs["Color"].default_value = (0.25, 0.5, 0.75, 1)
cube.data.materials.append(material)
bpy.ops.object.camera_add(location=(0, 0, 5))
scene.camera = bpy.context.object
scene.camera.name = "Camera"
bpy.ops.object.light_add(type="AREA", location=(0, 0, 4))
bpy.context.object.data.energy = 100
scene.name = "선택 Scene"
scene.render.engine = "CYCLES"
scene.cycles.device = "GPU"
scene.cycles.samples = 2
scene.render.resolution_x = 24
scene.render.resolution_y = 20
scene.render.resolution_percentage = 50
scene.render.image_settings.color_mode = "RGBA"
scene.render.filepath = "//원본 출력/"
scene.render.use_file_extension = False
scene.view_layers[0].aovs.add().name = "UserAOV"
# 연결된 별도 File Output은 실행 시 억제되어야 한다.
compositor = bpy.data.node_groups.new("합성", "CompositorNodeTree")
compositor.interface.new_socket(name="Image", in_out="OUTPUT", socket_type="NodeSocketColor")
render_layers = compositor.nodes.new("CompositorNodeRLayers")
group_output = compositor.nodes.new("NodeGroupOutput")
compositor.links.new(render_layers.outputs["Image"], group_output.inputs["Image"])
file_output = compositor.nodes.new("CompositorNodeOutputFile")
file_output.file_output_items.new("RGBA", "Image")
file_output.directory = str(root / "금지 출력")
compositor.links.new(render_layers.outputs["Image"], file_output.inputs["Image"])
scene.compositing_node_group = compositor
for name, media_type, file_format in (("png", "IMAGE", "PNG"), ("exr", "IMAGE", "OPEN_EXR"),
                                       ("multilayer", "MULTI_LAYER_IMAGE", "OPEN_EXR_MULTILAYER"), ("movie", "VIDEO", "FFMPEG")):
    # Blender 5.2의 합성 최종 출력은 단일 Composite이므로 AOV 보존은 원래 패스가 출력되는 Scene으로 검증한다.
    scene.compositing_node_group = None if name == "multilayer" else compositor
    scene.render.image_settings.media_type = media_type
    scene.render.image_settings.file_format = file_format
    bpy.ops.wm.save_as_mainfile(filepath=str(root / (name + ".blend")))
scene.render.image_settings.media_type = "IMAGE"
scene.render.image_settings.file_format = "PNG"
scene.render.resolution_x = 512
scene.render.resolution_y = 512
scene.cycles.samples = 1000000
scene.cycles.use_adaptive_sampling = False
bpy.ops.wm.save_as_mainfile(filepath=str(root / "slow.blend"))
scene.render.resolution_x = 24
scene.render.resolution_y = 20
scene.cycles.samples = 2
image = bpy.data.images.new("누락 에셋", width=1, height=1)
image.use_fake_user = True
image.source = "FILE"
image.filepath = "//missing.png"
bpy.ops.wm.save_as_mainfile(filepath=str(root / "missing.blend"))
image.filepath = str(root / "outside.png")
bpy.ops.wm.save_as_mainfile(filepath=str(root / "external.blend"))
bpy.data.images.remove(image)
scene.camera = None
bpy.ops.wm.save_as_mainfile(filepath=str(root / "failure.blend"))
