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
    throw Object.assign(new Error(info.message || '请求失败，请稍后再试'), { status: response.status })
  }
  return response.json()
}
