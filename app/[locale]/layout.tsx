import "./globals.css";

import { NextIntlClientProvider } from "next-intl";
import { getMessages, unstable_setRequestLocale } from "next-intl/server";
import { Inter } from "next/font/google";

import { locales } from "@/locales";

import type { Metadata } from "next";
const inter = Inter({ subsets: ["latin"] });

const APP_TITLE = "Pattern Projector";
const APP_DESCRIPTION =
  "Calibrates projectors for projecting sewing patterns with accurate scaling and without perspective distortion";
const APP_URL = "https://www.patternprojector.com/";

export const metadata: Metadata = {
  metadataBase: new URL(APP_URL),
  description: "Calibrate your projector for sewing patterns",
  viewport:
    "width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no",
  applicationName: APP_TITLE,
  title: APP_TITLE,
  manifest: "/manifest.webmanifest",
  appleWebApp: {
    capable: true,
    statusBarStyle: "default",
    title: APP_TITLE,
    // startUpImage: [],
  },
  formatDetection: {
    telephone: false,
  },
  openGraph: {
    type: "website",
    siteName: APP_TITLE,
    title: APP_TITLE,
    description: APP_DESCRIPTION,
    url: APP_URL,
  },
  twitter: {
    card: "summary",
    title: APP_TITLE,
    description: APP_DESCRIPTION,
  },
  themeColor: "#000",
};

export function generateStaticParams() {
  return locales.map((locale) => ({ locale }));
}

export default async function LocaleLayout({
  children,
  params: { locale },
}: {
  children: React.ReactNode;
  params: { locale: string };
}) {
  unstable_setRequestLocale(locale);
  const messages = await getMessages();

  return (
    <html lang={locale}>
      <body
        className={inter.className}
        style={{
          overscrollBehavior: "none",
          overflow: "hidden",
          height: "100vh",
          paddingTop: "env(safe-area-inset-top)",
        }}
      >
        <NextIntlClientProvider locale={locale} messages={messages}>
          {children}
        </NextIntlClientProvider>
      </body>
    </html>
  );
}
