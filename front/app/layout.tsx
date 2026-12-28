"use client";

import type { Metadata } from "next";
import "./globals.css";
import Sidebar from "./components/Sidebar";
import ContentArea from "./components/ContentArea";

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="zh-CN">
      <head>
        <title>Get Jobs - 自动投递管理</title>
        <meta name="description" content="多平台招聘自动投递工具" />
        <link
          rel="icon"
          href="data:image/svg+xml,<svg xmlns=%22http://www.w3.org/2000/svg%22 viewBox=%220 0 100 100%22><rect width=%22100%22 height=%22100%22 rx=%2216%22 fill=%22%232563eb%22/><text x=%2250%22 y=%2268%22 font-size=%2252%22 fill=%22white%22 text-anchor=%22middle%22 font-family=%22sans-serif%22>GJ</text></svg>"
          type="image/svg+xml"
        />
      </head>
      <body>
        <div className="flex min-h-screen">
          <Sidebar />
          <ContentArea>{children}</ContentArea>
        </div>
      </body>
    </html>
  );
}
