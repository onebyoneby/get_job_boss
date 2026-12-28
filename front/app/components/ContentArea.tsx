'use client'

import { ReactNode } from 'react'

export default function ContentArea({ children }: { children: ReactNode }) {
  return (
    <main className="flex-1 ml-52 bg-background min-h-screen">
      <div className="max-w-[1100px] mx-auto px-6 py-5">{children}</div>
    </main>
  )
}
