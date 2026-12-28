import NotOpen from '@/app/components/NotOpen'

export const metadata = { title: '智联招聘 - 暂未开放' }

// 智联招聘暂未开放：布局不渲染 children，平台页与其子路由（如 /zhilian/analysis）都不会挂载。
// 需要恢复时删除本文件，并从 lib/platformGate.ts 的 OPEN_PLATFORMS 中加回 'zhilian'。
export default function ZhilianLayout() {
  return <NotOpen platform="智联招聘" />
}
