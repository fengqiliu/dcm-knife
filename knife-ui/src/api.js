const storageKey = 'dcmknife.session'

export function setSession(id) {
  if (id) sessionStorage.setItem(storageKey, id)
  else sessionStorage.removeItem(storageKey)
}

function headers() {
  const id = sessionStorage.getItem(storageKey)
  return { 'X-Dcmknife-Request': '1', ...(id ? { Authorization: 'Bearer ' + id } : {}) }
}

function failure(status, result) {
  if (status === 401) {
    setSession(null)
    window.dispatchEvent(new Event('session-expired'))
  }
  const fallback = status === 401 ? '口令错误或会话已过期' : status === 403
    ? '访问被拒绝，请检查共享目录和访问地址' : '服务请求失败（HTTP ' + status + '）'
  const error = new Error(result?.message || fallback)
  error.hint = result?.hint
  error.code = result?.code
  error.confirmationNode = result?.confirmationNode
  return error
}

export async function request(path, method = 'GET', data, binary = false) {
  const response = await fetch(path, {
    method,
    headers: { ...headers(), 'Content-Type': 'application/json' },
    body: data === undefined ? undefined : JSON.stringify(data),
  })
  if (binary && response.ok) return response.blob()
  const result = await response.json().catch(() => null)
  if (!response.ok) throw failure(response.status, result)
  return result
}

export function query(path, params) {
  return path + '?' + new URLSearchParams(params).toString()
}

export function upload(dir, file, progress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', query('/api/files/upload', { dir, name: file.name }))
    for (const [key, value] of Object.entries(headers())) xhr.setRequestHeader(key, value)
    xhr.responseType = 'json'
    xhr.upload.onprogress = e => { if (e.lengthComputable) progress(Math.floor(e.loaded * 100 / e.total)) }
    xhr.onerror = () => reject(new Error('网络中断，请检查服务器连接'))
    xhr.onload = () => xhr.status === 201 ? resolve(xhr.response) : reject(failure(xhr.status, xhr.response))
    xhr.send(file)
  })
}
