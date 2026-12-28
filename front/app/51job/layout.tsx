import NotOpen from '@/app/components/NotOpen'

export const metadata = { title: '51job - 暂未开放' }

// 51job 暂未开放：布局不渲染 children，平台页与其子路由（如 /51job/analysis）都不会挂载。
// 需要恢复时删除本文件，并从 lib/platformGate.ts 的 OPEN_PLATFORMS 中加回 '51job'。
export default function Job51Layout() {
  return <NotOpen platform="51job" />
}
