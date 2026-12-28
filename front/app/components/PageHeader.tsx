'use client'

import { ReactNode } from 'react'

export default function PageHeader({
  title,
  subtitle,
  actions,
}: {
  title: string
  subtitle?: string
  actions?: ReactNode
}) {
  return (
    <div className="sticky top-0 z-30 -mx-4 px-4 py-2 -mt-2 mb-4 min-h-[2.5rem] bg-background/95 backdrop-blur border-b border-border/60 flex items-center gap-4">
      <div className="flex-1">
        <h1 className="text-base font-semibold">{title}</h1>
        {subtitle && <p className="text-xs text-muted-foreground mt-0.5">{subtitle}</p>}
      </div>
      {actions && <div className="flex items-center gap-2">{actions}</div>}
    </div>
  )
}
