/** 调用本机后端接口。失败时抛出 Error：message 为服务端的中文原因，hint 为下一步建议。 */
export async function request(path, method = 'GET', data) {
  const response = await fetch(path, {
    method,
    headers: { 'Content-Type': 'application/json', 'X-Dcmknife-Request': '1' },
    body: data === undefined ? undefined : JSON.stringify(data),
  })
  let result = null
  try {
    result = await response.json()
  } catch {
    result = null
  }
  if (!response.ok) {
    const error = new Error(result?.message || `服务请求失败（HTTP ${response.status}）`)
    error.hint = result?.hint
    error.code = result?.code
    throw error
  }
  return result
}

export function query(path, params) {
  return path + '?' + new URLSearchParams(params).toString()
}
