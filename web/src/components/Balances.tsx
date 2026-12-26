import type { Session } from '../api'
import type { Book } from '../feed/market'
import type { AccountMessage } from '../feed/messages'
import { formatCash, formatCount, formatEnd, tradingResult } from '../money'

export function Balances({ books, account, session }: {
  books: readonly Book[]; account: AccountMessage | null; session: Session
}) {
  if (!account) return <section className="balances" aria-busy="true" />
  const cash = account.cash + account.reservedCash
  const shares = account.holdings.map((holding) => holding.available + holding.reserved)
  const total = cash + shares.reduce((sum, count, i) => sum + count * books[i]!.lastPrice, 0)
  const result = tradingResult(total, session, books.map((book) => book.lastPrice))
  return (
    <section className="balances" aria-label="Balances">
      <h2>Balances</h2>
      <table>
        <thead className="hidden"><tr><th>Asset</th><th>Amount</th><th>Reserved</th></tr></thead>
        <tbody>
          <tr>
            <th scope="row">Cash</th>
            <td>{formatCash(account.cash)}</td>
            <td className="reserved">{account.reservedCash > 0 && `${formatCash(account.reservedCash)} held`}</td>
          </tr>
          {books.map((book, i) => (
            <tr key={book.symbol}>
              <th scope="row">{book.symbol}</th>
              <td>{formatCount(account.holdings[i]!.available)}</td>
              <td className="reserved">
                {account.holdings[i]!.reserved > 0 && `${formatCount(account.holdings[i]!.reserved)} held`}
              </td>
            </tr>
          ))}
        </tbody>
        <tfoot>
          <tr><th scope="row">Total value</th><td colSpan={2}>{formatCash(total)}</td></tr>
          <tr>
            <th scope="row">Trading result</th>
            <td colSpan={2}>{result > 0 && '+'}{result < 0 && '−'}{formatCash(Math.abs(result))}</td>
          </tr>
        </tfoot>
      </table>
      <p className="aside">Guest {session.account}, ends {formatEnd(session.expiresAt)}</p>
    </section>
  )
}
