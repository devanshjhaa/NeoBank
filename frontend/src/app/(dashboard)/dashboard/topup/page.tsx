"use client";

import { useEffect, useState } from "react";
import { walletApi } from "@/lib/api";
import type { WalletResponse } from "@/lib/api";
import { formatCurrency } from "@/lib/utils";

export default function TopupPage() {
  const [wallet, setWallet] = useState<WalletResponse | null>(null);

  useEffect(() => {
    walletApi.getMyWallet().then(setWallet).catch(() => {});
  }, []);

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-[22px] font-bold text-slate-900 dark:text-white tracking-tight">Top Up Wallet</h1>
        <p className="text-[13px] text-slate-500 dark:text-slate-400 mt-0.5">Add funds to your NeoBank wallet</p>
      </div>

      {wallet && (
        <div className="bg-gradient-to-r from-emerald-600 via-emerald-700 to-teal-700 rounded-2xl p-5 flex items-center justify-between">
          <div>
            <p className="text-[12px] text-emerald-200 font-medium">Current Balance</p>
            <p className="text-[26px] font-bold text-white tracking-tight mt-0.5">{formatCurrency(wallet.balance)}</p>
          </div>
          <div className="w-12 h-12 rounded-xl bg-white/10 flex items-center justify-center" aria-hidden="true">
            <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="white" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <rect x="1" y="4" width="22" height="16" rx="2" ry="2" />
              <line x1="1" y1="10" x2="23" y2="10" />
            </svg>
          </div>
        </div>
      )}

      <section aria-labelledby="topup-paused-title" className="rounded-xl border border-amber-200 bg-amber-50 p-5 dark:border-amber-800/60 dark:bg-amber-950/30">
        <h2 id="topup-paused-title" className="text-[14px] font-semibold text-amber-950 dark:text-amber-200">
          Top-ups are temporarily unavailable
        </h2>
        <p className="mt-1.5 text-[13px] leading-relaxed text-amber-900/80 dark:text-amber-100/80">
          We are setting up verified payment confirmation. Please don&apos;t start a top-up; this flow cannot add funds to your wallet yet.
        </p>
      </section>
    </div>
  );
}
