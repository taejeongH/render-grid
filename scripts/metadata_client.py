"""검증 도구에서 선택 파일 분석을 접수하고 성공 결과가 준비될 때까지 기다린다."""
import json
import time
import urllib.error
import urllib.parse
import urllib.request


def ensure_metadata(base, project_id, blend_file, timeout=240):
    path = f'/api/v1/projects/{project_id}/analyses?' + urllib.parse.urlencode({'blendFile': blend_file})

    def read(path, method='GET'):
        with urllib.request.urlopen(urllib.request.Request(base.rstrip('/') + path, method=method), timeout=30) as response:
            return json.load(response)

    try:
        state = read(path, 'POST')
    except urllib.error.HTTPError as failure:
        # 과거 SHA의 동기 서버를 검증할 때만 기존 API로 호환한다. 서버 오류를 성공으로 간주하지 않는다.
        if failure.code not in (404, 405):
            raise
        return read(f'/api/v1/projects/{project_id}/scenes?' + urllib.parse.urlencode({'blendFile': blend_file}))
    deadline = time.monotonic() + timeout
    while True:
        if state.get('result') is not None:
            return state['result']
        if state['status'] == 'FAILED':
            raise RuntimeError(f"분석 결과를 사용할 수 없습니다: {state.get('errorCode') or state['status']}")
        if time.monotonic() >= deadline:
            raise TimeoutError('선택 파일의 분석 대기 시간이 초과되었습니다.')
        time.sleep(.2)
        state = read(path)
