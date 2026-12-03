import Link from "next/link";

export default function PayoutPage() {
  return (
    <main className="mx-auto max-w-3xl p-4 sm:p-6">
      <section
        aria-labelledby="payout-unavailable-title"
        className="rounded-2xl border border-slate-200 bg-white p-6 shadow-sm dark:border-slate-700 dark:bg-[#111827] sm:p-8"
      >
        <div
          aria-hidden="true"
          className="mb-5 flex h-12 w-12 items-center justify-center rounded-xl bg-amber-50 text-amber-700 dark:bg-amber-900/30 dark:text-amber-300"
        >
          <svg
            width="22"
            height="22"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.8"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path d="M10.3 3.9 1.8 18.2A2 2 0 0 0 3.5 21h17a2 2 0 0 0 1.7-2.8L13.7 3.9a2 2 0 0 0-3.4 0Z" />
            <path d="M12 9v4m0 4h.01" />
          </svg>
        </div>

        <p className="mb-2 text-xs font-semibold uppercase tracking-wide text-slate-500 dark:text-slate-400">
          Bank payouts
        </p>
        <h1
          id="payout-unavailable-title"
          className="text-xl font-semibold text-slate-900 dark:text-white"
        >
          Payouts are temporarily unavailable
        </h1>
        <p className="mt-3 max-w-2xl text-sm leading-6 text-slate-600 dark:text-slate-300">
          NeoBank 2.0 does not currently have a verified payout provider and reconciliation flow.
          New payout requests are disabled, so this page will not submit a transfer or debit your wallet.
        </p>
        <p className="mt-3 max-w-2xl text-sm leading-6 text-slate-600 dark:text-slate-300">
          Existing unresolved payouts remain in an unknown state and are not automatically refunded
          based only on elapsed time.
        </p>

        <Link
          href="/dashboard/wallet"
          className="mt-6 inline-flex min-h-11 items-center justify-center rounded-xl bg-blue-600 px-4 text-sm font-semibold text-white transition-colors hover:bg-blue-700 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-blue-500 focus-visible:ring-offset-2 dark:focus-visible:ring-offset-[#111827]"
        >
          Return to wallet
        </Link>
      </section>
    </main>
  );
}
