import Link from 'next/link'

export default function NotOpen({ platform }: { platform: string }) {
  return (
    <div className="flex min-h-[60vh] flex-col items-center justify-center">
      <div className="panel px-10 py-10 text-center">
        <div className="text-lg font-medium">{platform}</div>
        <div className="mt-1.5 text-sm text-muted-foreground">该平台暂未开放，目前仅支持 Boss直聘</div>
        <Link
          href="/boss"
          className="mt-5 inline-block rounded-md border border-border px-3 py-1.5 text-sm text-foreground hover:bg-secondary"
        >
          前往 Boss直聘
        </Link>
      </div>
    </div>
  )
}
