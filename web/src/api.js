export async function api(path, method = 'GET', data) {
  const response = await fetch('/api' + path, {
    method,
    headers: {
      'X-Zhiping-Request': 'web',
      ...(data === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    body: data === undefined ? undefined : JSON.stringify(data),
  })
  if (!response.ok) {
    const info = await response.json().catch(() => ({}))
    const requestId = response.headers.get('X-Request-Id')
    const message = info.message || '请求失败，请稍后再试'
    const reference = response.status >= 500 && /^[0-9a-f-]{36}$/.test(requestId || '') ? '（请求编号 ' + requestId + '）' : ''
    throw Object.assign(new Error(message + reference), { status: response.status, requestId })
  }
  return response.json()
}
