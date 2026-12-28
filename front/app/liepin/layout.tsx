import NotOpen from '@/app/components/NotOpen'

export const metadata = { title: '猎聘 - 暂未开放' }

// 猎聘暂未开放：布局不渲染 children，平台页与其子路由（如 /liepin/analysis）都不会挂载。
// 需要恢复时删除本文件，并从 lib/platformGate.ts 的 OPEN_PLATFORMS 中加回 'liepin'。
export default function LiepinLayout() {
  return <NotOpen platform="猎聘" />
}
