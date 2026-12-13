"""UUID 임시 root 한 곳만 사용하는 TEST-only Windows receipt adapter. 센서 호출은 없다."""
import json
import os
from pathlib import Path
import stat
from controller_os_observation import check


def _identity(info):
    check(info.st_ino > 0, 'WRITE_UNCONFIRMED')
    return info.st_dev, info.st_ino, info.st_birthtime_ns


def _plain(path, directory):
    info = path.lstat()
    check(not info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT
          and not stat.S_ISLNK(info.st_mode), 'WRITE_UNCONFIRMED')
    check(stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode), 'WRITE_UNCONFIRMED')
    if not directory:
        check(info.st_nlink == 1, 'WRITE_UNCONFIRMED')
    return info


class ReceiptFilesystem:
    """열린 자기 파일과 생성한 파일 identity만 추적한다. 운영 root/ACL lease 구현이 아니다."""
    def __init__(self, root):
        check(os.name == 'nt', 'WRITE_UNCONFIRMED')
        self.root = Path(root)
        parent = Path(os.environ['TEMP'])
        check(parent.is_absolute() and self.root.is_absolute() and self.root.parent == parent,
              'WRITE_UNCONFIRMED')
        suffix = self.root.name.removeprefix('rendergrid-wsensor0-fs-')
        check(self.root.name == 'rendergrid-wsensor0-fs-'+suffix and len(suffix) == 32
              and all(char in '0123456789abcdef' for char in suffix), 'WRITE_UNCONFIRMED')
        self.ancestors = [(path, _identity(_plain(path, True))) for path in (parent, *parent.parents)]
        # mkdir는 기존 root를 인수하지 않는다. tempfile의 외부 writable probe도 사용하지 않는다.
        self.root.mkdir(exist_ok=False)
        self.root_identity = _identity(_plain(self.root, True))
        self.token, self.handles, self.files = object(), {}, {}
        self.events, self.written, self.read = [], 0, 0

    def check_root(self, token, run):
        check(token is self.token and type(run) is str and len(run) == 32
              and all(char in '0123456789abcdef' for char in run), 'WRITE_UNCONFIRMED')
        check(_identity(_plain(self.root, True)) == self.root_identity, 'WRITE_UNCONFIRMED')
        for path, identity in self.ancestors:
            check(_identity(_plain(path, True)) == identity, 'WRITE_UNCONFIRMED')
        return True

    def _path(self, run, name, suffix):
        self.check_root(self.token, run)
        check(name == run+suffix, 'WRITE_UNCONFIRMED')
        return self.root/name

    def _file(self, handle):
        row = self.handles[handle]
        self.check_root(self.token, row['run'])
        check(_identity(_plain(row['path'], False)) == row['identity'], 'WRITE_UNCONFIRMED')
        check(_identity(os.fstat(row['file'].fileno())) == row['identity'], 'WRITE_UNCONFIRMED')
        return row

    def storage(self, run, source):
        self.check_root(self.token, run)
        check(type(source) is str and len(source) == 40
              and all(char in '0123456789abcdef' for char in source), 'WRITE_UNCONFIRMED')

        def create_new(token, name):
            self.check_root(token, run)
            path = self._path(run, name, '.partial.json')
            file = path.open('xb')
            handle = object()
            row = {'file': file, 'path': path, 'run': run, 'payload': None, 'closeAttempted': False}
            self.handles[handle] = row
            try:
                row['identity'] = _identity(os.fstat(file.fileno()))
                check(_identity(_plain(path, False)) == row['identity'], 'WRITE_UNCONFIRMED')
                self.files[path] = row
            except BaseException:
                row['closeAttempted'] = True
                file.close()
                raise
            self.events.append({'operation': 'create', 'name': name})
            return handle

        def write(handle, payload):
            row = self._file(handle)
            check(type(payload) is bytes and self.written+len(payload) <= 16*1024*1024,
                  'WRITE_UNCONFIRMED')
            count = row['file'].write(payload)
            self.written += count
            row['payload'] = payload if count == len(payload) else None
            self.events.append({'operation': 'write', 'bytes': count})
            return count

        def flush(handle):
            self._file(handle)['file'].flush()
            self.events.append({'operation': 'flush', 'returned': True})
            return True

        def fsync(handle):
            os.fsync(self._file(handle)['file'].fileno())
            self.events.append({'operation': 'fsync', 'returned': True})
            return True

        def close(handle):
            row = self.handles[handle]
            check(not row['closeAttempted'], 'WRITE_UNCONFIRMED')
            row['closeAttempted'] = True
            # root 검사와 무관하게 확정된 자기 file object만 닫는다.
            row['file'].close()
            self.events.append({'operation': 'close', 'returned': True})
            return True

        def publish_new(token, temporary, final):
            self.check_root(token, run)
            before, after = self._path(run, temporary, '.partial.json'), self._path(run, final, '.receipt.json')
            row = self.files[before]
            check(row['file'].closed and _identity(_plain(before, False)) == row['identity'], 'WRITE_UNCONFIRMED')
            # Windows 한정. 기존 final은 rename 자체가 거부하며 replace/fallback은 없다.
            os.rename(before, after)
            row['path'] = after
            self.files[after] = self.files.pop(before)
            check(_identity(_plain(after, False)) == row['identity'], 'WRITE_UNCONFIRMED')
            self.events.append({'operation': 'publish', 'name': final})
            return True

        def accept(token, name, size):
            self.check_root(token, run)
            path = self._path(run, name, '.receipt.json')
            row = self.files[path]
            check(_identity(_plain(path, False)) == row['identity'] and type(size) is int
                  and size >= 0 and self.read+size+1 <= 16*1024*1024, 'WRITE_UNCONFIRMED')
            with path.open('rb') as file:
                check(_identity(os.fstat(file.fileno())) == row['identity'], 'WRITE_UNCONFIRMED')
                payload = file.read(size+1)
                self.read += len(payload)
                check(_identity(os.fstat(file.fileno())) == row['identity'], 'WRITE_UNCONFIRMED')
            check(len(payload) == size and payload == row['payload'], 'WRITE_UNCONFIRMED')
            value = json.loads(payload.decode('utf-8'))
            check(value['context']['runId'] == run and value['context']['sourceCommit'] == source
                  and value['complete'] is False and value['admission'] == 'NOT_ADMITTED', 'WRITE_UNCONFIRMED')
            self.events.append({'operation': 'accept', 'readbackBytes': len(payload), 'contextMatched': True})
            return True

        return {'injected_only': True, 'check_root': self.check_root, 'create_new': create_new,
                'write': write, 'flush': flush, 'fsync': fsync, 'close': close,
                'publish_new': publish_new, 'accept': accept}

    def inventory(self):
        self.check_root(self.token, '0'*32)
        return [{'name': path.name, 'bytes': _plain(path, False).st_size} for path in sorted(self.root.iterdir())]

    def cleanup(self):
        # unknown/close 미확인이면 보존한다. 재귀 삭제나 모르는 path 삭제는 하지 않는다.
        self.check_root(self.token, '0'*32)
        check(set(self.root.iterdir()) == set(self.files), 'WRITE_UNCONFIRMED')
        check(all(row['file'].closed for row in self.handles.values()), 'WRITE_UNCONFIRMED')
        for path, row in list(self.files.items()):
            self.check_root(self.token, row['run'])
            check(_identity(_plain(path, False)) == row['identity'], 'WRITE_UNCONFIRMED')
            path.unlink()
            del self.files[path]
        self.check_root(self.token, '0'*32)
        self.root.rmdir()
        return True
