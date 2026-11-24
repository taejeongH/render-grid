export interface Project {
  id: number
  name: string
  blendFiles: string[]
  status: 'ACTIVE' | 'DELETING'
  jobCount: number
  activeAnalyses: number
}

export interface Scene {
  name: string
  startFrame: number
  endFrame: number
}

export interface Metadata {
  scenes: Scene[]
  diagnostics: { code: string; path: string; message: string }[]
}

export interface MetadataAnalysis {
  id: number
  status: 'PENDING' | 'ANALYZING' | 'READY' | 'FAILED'
  attempts: number
  errorCode: string | null
  errorMessage: string | null
  recoveryRequired: boolean
  result: Metadata | null
  resultVersion: string | null
}

export interface CreatedSceneJob {
  sceneName: string
  jobId: number
  status: string
  totalTasks: number
}

export interface BatchCreatedJobs {
  jobs: CreatedSceneJob[]
  totalTasks: number
}

export interface JobInput {
  outputPrefix?: string | null
  projectId: number
  blendFile: string
  sceneName: string
  startFrame: number
  endFrame: number
}

// 서버의 공개 오류 코드·메시지를 표시하고 네트워크·응답 파싱 실패를 구분한다.
export async function request<T>(path: string, options?: RequestInit): Promise<T> {
  let response: Response
  try {
    response = await fetch(`/api/v1${path}`, options)
  } catch {
    throw new Error('서버에 연결할 수 없습니다. 네트워크 상태를 확인해 주세요.')
  }
  if (!response.ok) {
    const error = await response.json().catch(() => null)
    if (typeof error?.code === 'string' && typeof error?.message === 'string') {
      throw new Error(`${error.message} (${error.code})`)
    }
    throw new Error(`요청을 처리하지 못했습니다. (HTTP ${response.status})`)
  }
  if (response.status === 204) return undefined as T
  if (response.status === 202 && !response.headers?.get('Content-Type')?.includes('application/json')) return undefined as T
  try {
    return await response.json() as T
  } catch {
    throw new Error('서버 응답을 읽을 수 없습니다.')
  }
}

// UI에서 요청 오류를 미리 안내하며 서버가 동일 업무 제한을 최종 검증한다.
export function validateFrames(start: string, end: string): string | null {
  if (!/^-?\d+$/.test(start) || !/^-?\d+$/.test(end)) return '시작·종료 프레임을 정수로 입력해 주세요.'
  const startFrame = Number(start)
  const endFrame = Number(end)
  if (startFrame < -1048574 || endFrame > 1048574 || startFrame > 1048574 || endFrame < -1048574) {
    return '프레임은 -1,048,574부터 1,048,574까지 입력할 수 있습니다.'
  }
  if (startFrame > endFrame) return '시작 프레임은 종료 프레임 이하여야 합니다.'
  if (endFrame - startFrame + 1 > 10000) return '한 Job은 최대 10,000프레임까지 요청할 수 있습니다.'
  return null
}

// 빈 입력은 기존 파일명을 유지한다. 자동 trim이나 잘못된 문자의 치환은 하지 않는다.
export function validateOutputPrefix(prefix: string): string | null {
  if (prefix === '') return null
  return /^[A-Za-z0-9_-]{1,64}$/.test(prefix) && !/^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i.test(prefix)
    ? null : '출력 접두사는 영문·숫자·밑줄·하이픈 1~64자이며 Windows 예약명은 사용할 수 없습니다.'
}
