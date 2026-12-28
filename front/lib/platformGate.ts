// 平台开放开关：目前只开放 Boss直聘，其余平台在界面上置灰、不可点击。
// 后续要放开某平台，把 key 加进 OPEN_PLATFORMS 即可（可选值：boss | liepin | zhilian | 51job）。
export const OPEN_PLATFORMS: string[] = ['boss']

export function isPlatformOpen(platform?: string): boolean {
  // 非平台入口（首页、系统配置等）不受限
  if (!platform) return true
  return OPEN_PLATFORMS.includes(platform)
}
