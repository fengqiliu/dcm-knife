// 仅在当前页面内传递一次，不把可能含患者信息的路径写入 URL 或浏览器存储。
let pending = ''

export function inspectFile(path) {
  pending = path
  location.hash = '#/files'
}

export function takeFile() {
  const path = pending
  pending = ''
  return path
}
