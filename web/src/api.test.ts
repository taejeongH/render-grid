import { expect, it, vi } from 'vitest'
import { request, validateFrames } from './api'

it.each([
  ['', '1'], ['1.5', '2'], ['1e2', '200'], ['9', '8'], ['-1048575', '0'], ['0', '1048575'], ['1', '10001'],
])('프레임 입력 %s ~ %s를 거부한다', (start, end) => {
  expect(validateFrames(start, end)).toBeTruthy()
})

it.each([['-1048574', '-1048574'], ['1048574', '1048574'], ['-5', '9994'], ['0', '0']])('허용 범위 %s ~ %s를 수락한다', (start, end) => {
  expect(validateFrames(start, end)).toBeNull()
})

it('연결 실패·비 JSON 오류·손상된 성공 응답을 안내한다', async () => {
  const fetchMock = vi.fn().mockRejectedValueOnce(new TypeError('network'))
    .mockResolvedValueOnce(new Response('<html>proxy error</html>', { status: 502 }))
    .mockResolvedValueOnce(new Response('invalid json'))
  vi.stubGlobal('fetch', fetchMock)
  await expect(request('/jobs')).rejects.toThrow('서버에 연결할 수 없습니다.')
  await expect(request('/jobs')).rejects.toThrow('HTTP 502')
  await expect(request('/jobs')).rejects.toThrow('서버 응답을 읽을 수 없습니다.')
})
