"""기존 입력을 열어 프레임 범위와 해상도만 바꾸고 보호 대상의 전후 상태를 비교한다."""

import hashlib
import json
from pathlib import Path
import sys

import bpy

sys.path.insert(0, str(Path(__file__).resolve().parent))
from measurement_fixture import settings


# 저장·재열기 과정에서 바뀌는 런타임 식별자는 씬 내용 비교에서 제외한다.
RUNTIME = {'rna_type', 'id_data', 'original', 'session_uid', 'is_updated', 'is_updated_data',
           'is_updated_transform', 'preview', 'users', 'is_runtime_data', 'is_evaluated',
           'is_missing', 'is_loaded', 'has_data', 'is_dirty', 'bindcode'}


def rna(value, ancestors=(), depth=0, expand_id=False):
    if value is None or isinstance(value, (str, bool, int, float)):
        return value
    if isinstance(value, bpy.types.ID) and not expand_id:
        return {'type': value.bl_rna.identifier, 'name': value.name_full}
    if hasattr(value, 'bl_rna') and hasattr(value, 'as_pointer'):
        identity = value.as_pointer()
        if identity in ancestors or depth > 12:
            return {'type': value.bl_rna.identifier, 'name': getattr(value, 'name', None)}
        result = {}
        for prop in value.bl_rna.properties:
            name = prop.identifier
            if name in RUNTIME:
                continue
            # 저장·재열기에 따른 압축 표현 변화는 속성값과 별도로 기록한다.
            if isinstance(value, bpy.types.Attribute) and name == 'storage_type' and prop.is_readonly:
                continue
            if isinstance(value, bpy.types.Scene) and name in {'frame_start', 'frame_end'}:
                continue
            if isinstance(value, bpy.types.RenderSettings) and name in {'resolution_x', 'resolution_y'}:
                continue
            result[name] = rna(getattr(value, name), (*ancestors, identity), depth + 1)
        if isinstance(value, bpy.types.ID):
            result['custom_properties'] = {key: rna(value[key]) for key in value.keys() if key != '_RNA_UI'}
        return result
    return [rna(item, ancestors, depth + 1) for item in value]


def protected_snapshot():
    result = {}
    for name in ('scenes', 'objects', 'meshes', 'cameras', 'lights', 'materials', 'textures',
                 'images', 'actions', 'armatures', 'node_groups', 'worlds', 'collections'):
        result[name] = {item.name_full: rna(item, expand_id=True) for item in getattr(bpy.data, name)}
    result['embedded_node_trees'] = {}
    for group in (bpy.data.materials, bpy.data.worlds, bpy.data.scenes):
        for item in group:
            for prop in item.bl_rna.properties:
                if prop.type == 'POINTER':
                    tree = getattr(item, prop.identifier)
                    if isinstance(tree, bpy.types.NodeTree):
                        key = f'{item.bl_rna.identifier}/{item.name_full}/{prop.identifier}'
                        result['embedded_node_trees'][key] = rna(tree, expand_id=True)
    return result


def main():
    source_path, destination_path, *size = sys.argv[sys.argv.index('--') + 1:]
    source, destination = Path(source_path), Path(destination_path)
    frames, resolution = map(int, size) if size else (2, 128)
    if frames < 1 or resolution < 1:
        raise ValueError('프레임 수와 해상도는 양수여야 합니다.')
    bpy.ops.wm.open_mainfile(filepath=str(source / 'measurement.blend'), load_ui=False)
    before = protected_snapshot()
    storage_before = {mesh.name_full: {item.name: item.storage_type for item in mesh.attributes} for mesh in bpy.data.meshes}
    old_settings = settings(bpy.data.scenes['선택 Scene'])
    scene = bpy.data.scenes['선택 Scene']
    scene.frame_start, scene.frame_end = 1, frames
    scene.render.resolution_x = scene.render.resolution_y = resolution
    bpy.ops.wm.save_as_mainfile(filepath=str(destination / 'measurement.blend'), relative_remap=False)
    bpy.ops.wm.open_mainfile(filepath=str(destination / 'measurement.blend'), load_ui=False)
    after = protected_snapshot()
    storage_after = {mesh.name_full: {item.name: item.storage_type for item in mesh.attributes} for mesh in bpy.data.meshes}
    new_settings = settings(bpy.data.scenes['선택 Scene'])
    for name, data in [('protected-before.json', before), ('protected-after.json', after),
                       ('settings.json', new_settings), ('settings-before.json', old_settings),
                       ('storage-before.json', storage_before), ('storage-after.json', storage_after)]:
        (destination / name).write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')
    if before != after:
        raise ValueError('허용한 프레임 범위와 해상도 외에 보호 대상의 상태가 달라졌습니다.')
    expected = {**old_settings, 'frames': [1, frames], 'resolution': [resolution, resolution]}
    if new_settings != expected:
        raise ValueError('프레임 범위와 해상도 이외의 렌더 설정이 달라졌습니다.')
    for path in source.rglob('*'):
        if path.is_file() and path.suffix != '.blend' and path.name != 'settings.json':
            target = destination / path.relative_to(source)
            if hashlib.sha256(path.read_bytes()).digest() != hashlib.sha256(target.read_bytes()).digest():
                raise ValueError('입력에 포함된 텍스처 또는 부속 파일이 달라졌습니다.')


if __name__ == '__main__':
    main()
