// The new card fields (a business on Vezmo's new card stack): the card typed in the sheet, its number and security code
// encrypted on the phone by the card vault's own SDK at Pay, never kept or sent in the clear; Vezmo's server pays it.
import type { VezmoApiError } from './api';
import type { CheckoutConfig, NextAction, VaultBilling, VaultCard } from './types';

export type CardBrand = 'visa' | 'mastercard' | 'amex' | 'discover' | 'other';

/** A card's network, from its first digits (for its mark, its length and its security code's). */
export function cardBrand(digits: string): CardBrand {
  const prefix = (n: number) => (digits.length >= n ? Number(digits.slice(0, n)) : -1);
  if (digits.startsWith('4')) return 'visa';
  if ((prefix(2) >= 51 && prefix(2) <= 55) || (prefix(4) >= 2221 && prefix(4) <= 2720)) return 'mastercard';
  if (digits.startsWith('34') || digits.startsWith('37')) return 'amex';
  if (digits.startsWith('6011') || digits.startsWith('65') || (prefix(3) >= 644 && prefix(3) <= 649)) return 'discover';
  return 'other';
}

const cvcLength = (b: CardBrand) => (b === 'amex' ? 4 : 3);
const maxDigits = (b: CardBrand) => (b === 'amex' ? 15 : 19);

function validLength(b: CardBrand, n: number) {
  switch (b) {
    case 'visa':
      return n === 13 || n === 16 || n === 19;
    case 'mastercard':
      return n === 16;
    case 'amex':
      return n === 15;
    case 'discover':
      return n >= 16 && n <= 19;
    default:
      return n >= 12 && n <= 19;
  }
}

/** The card checks the web checkout's card fields make, in its words. */
export const CARD_WORDS = {
  numberIncomplete: 'Your card number is incomplete.',
  numberInvalid: 'Your card number is invalid.',
  expiryIncomplete: 'Your card’s expiration date is incomplete.',
  expiryPast: 'Your card’s expiration date is in the past.',
  cvcIncomplete: 'Your card’s security code is incomplete.',
};

export const digitsOf = (s: string) => s.replace(/\D/g, '');

export function luhn(digits: string): boolean {
  if (!digits) return false;
  let sum = 0;
  [...digits].reverse().forEach((c, i) => {
    let d = Number(c);
    if (i % 2 === 1) {
      d *= 2;
      if (d > 9) d -= 9;
    }
    sum += d;
  });
  return sum % 10 === 0;
}

/** "4242424242424242" → "4242 4242 4242 4242" (American Express: 4 6 5). */
export function formatNumber(raw: string): string {
  const d = digitsOf(raw);
  const brand = cardBrand(d);
  const groups = brand === 'amex' ? [4, 6, 5] : [4, 4, 4, 4, 3];
  let rest = d.slice(0, maxDigits(brand));
  const out: string[] = [];
  for (const g of groups) {
    if (!rest) break;
    out.push(rest.slice(0, g));
    rest = rest.slice(g);
  }
  return out.join(' ');
}

/** "1228" → "12 / 28"; a first digit above 1 is a month on its own ("4" → "04"). */
export function formatExpiry(raw: string): string {
  let d = digitsOf(raw);
  if (d.length === 1 && d > '1') d = `0${d}`;
  d = d.slice(0, 4);
  return d.length > 2 ? `${d.slice(0, 2)} / ${d.slice(2)}` : d;
}

/** The month and the four-digit year, or null while incomplete or not a month. */
export function expiryOf(text: string): { month: number; year: number } | null {
  const d = digitsOf(text);
  if (d.length !== 4) return null;
  const month = Number(d.slice(0, 2));
  if (month < 1 || month > 12) return null;
  return { month, year: 2000 + Number(d.slice(2)) };
}

/** What is wrong with the card, or null. */
export function cardProblem(number: string, expiry: string, cvc: string, now = new Date()): string | null {
  const d = digitsOf(number);
  const brand = cardBrand(d);
  if (!validLength(brand, d.length)) return d.length < maxDigits(brand) ? CARD_WORDS.numberIncomplete : CARD_WORDS.numberInvalid;
  if (!luhn(d)) return CARD_WORDS.numberInvalid;
  const e = expiryOf(expiry);
  if (!e) return CARD_WORDS.expiryIncomplete;
  const y = now.getFullYear();
  const m = now.getMonth() + 1;
  if (e.year < y || (e.year === y && e.month < m)) return CARD_WORDS.expiryPast;
  if (digitsOf(cvc).length !== cvcLength(brand)) return CARD_WORDS.cvcIncomplete;
  return null;
}

/** The card and who pays, for one press of Pay. Its number and security code are dropped once encrypted; never printed. */
export class VaultEntry {
  readonly last4: string;
  readonly brand: CardBrand;
  constructor(
    public number: string,
    readonly expMonth: number,
    readonly expYear: number,
    public cvc: string,
    readonly billing: VaultBilling,
  ) {
    this.last4 = number.slice(-4);
    this.brand = cardBrand(number);
  }
  /** The card in the clear is no longer needed (encrypted, or not sent). */
  wipe() {
    this.number = '';
    this.cvc = '';
  }
  toString() {
    return `VaultEntry(•••• ${this.last4})`;
  }
  toJSON() {
    return this.toString();
  }
}

/**
 * A press of Pay that Vezmo hasn't decided yet: its id, its card encrypted once and who pays. It is sent again exactly
 * as it was (Vezmo knows a press by them) before any other, until Vezmo decides it. Never the card in the clear.
 */
export interface VaultPress {
  id: string;
  card: VaultCard;
  billing: VaultBilling;
  last4: string;
  brand: string | null;
}

/** Encrypts one card value for the card vault (the sheet's provider; a fake in tests). */
export type CardEncrypter = (value: string) => Promise<string>;

export type BankStepOutcome = 'done' | 'closed';

/** Opens the bank's page (3D Secure) in the sheet's web view. */
export interface BankStepPort {
  open(url: string, again: boolean): Promise<BankStepOutcome>;
  close(): void;
}

/** Where a bank step ends: Vezmo's return page (`…/pay/return`). */
export function isBankStepReturn(url: string | null | undefined): boolean {
  const m = /^(https):\/\/[^/?#]+([^?#]*)/i.exec(url ?? '');
  return !!m && (m[2] ?? '').replace(/\/+$/, '').endsWith('/pay/return');
}

/** The same step the page shows (the bank's page may be signed anew on every read: compared without its query). */
export function sameStep(a: NextAction | null | undefined, b: NextAction | null | undefined): boolean {
  if (!a || !b || a.type !== b.type) return false;
  if (a.type === 'authenticate') return a.authenticationSessionId === b.authenticationSessionId;
  const page = (u?: string | null) => (u ?? '').replace(/[?#].*$/, '');
  return page(a.url) === page(b.url);
}

/**
 * Vezmo answered about this payment for good: a decline (400), a request it can't take (422), a conflict that won't
 * change (409), never a payment still in progress or already paid.
 */
export function definite(e: VezmoApiError): boolean {
  const s = e.httpStatus;
  return s === 400 || s === 422 || (s === 409 && e.reason !== 'payment_in_progress' && e.reason !== 'already_paid');
}

/** Vezmo busy for a moment (the network, a time-out, a limit, a server error, a step under way): ask again later. */
export function askAgain(e: VezmoApiError): boolean {
  const s = e.httpStatus;
  return s == null || s === 408 || s === 429 || s >= 500 || e.reason === 'payment_in_progress';
}

/** Vezmo refused the held press for good (a decline, a request it can't take): the card just typed may go instead. */
export const freesPress = (e: VezmoApiError) => definite(e) && e.reason !== 'card_engine_changed';

/** An email address as Vezmo takes one (so the buyer never sees the server's own check). */
export const isEmail = (s: string) => /^[A-Za-z0-9._%+'-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}$/.test(s);

/**
 * …/pay got no answer to trust (none, a time-out, a server error, an answer it couldn't read): the payment may have
 * been taken. `not_started` is Vezmo saying it wasn't.
 */
export function outcomeUnknown(e: VezmoApiError): boolean {
  if (e.reason === 'not_started') return false;
  const s = e.httpStatus;
  return s == null || s === 408 || s >= 500 || (s >= 200 && s < 300);
}

/** The new card fields' bank step (the web checkout's words). */
export const BANK_STEP_CLOSED = 'You closed your bank’s page. Nothing was charged.';
export const BANK_STEP_AGAIN = 'Your bank asked to verify this payment again. Nothing was charged; please try again.';
/** At most three bank steps for one payment (as the web checkout). */
export const MAX_BANK_STEPS = 3;

/** One id per press of Pay (RFC 4122 v4), without a dependency. */
export function newRequestId(): string {
  const c = (globalThis as { crypto?: { randomUUID?: () => string } }).crypto;
  if (c?.randomUUID) return c.randomUUID();
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (ch) => {
    const r = (Math.random() * 16) | 0;
    return (ch === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

/**
 * Who pays, as sent: what the buyer typed where asked, else the session's own (a subscription's pay takes no fallback).
 */
export function billingOf(
  config: CheckoutConfig,
  asks: ReturnType<typeof vaultAsks>,
  typed: { name: string; email: string; postalCode: string; country: string },
): VaultBilling {
  const known = (v?: string | null) => v?.trim() || undefined;
  // As long as Vezmo takes them.
  const out: VaultBilling = {
    name: asks.name ? typed.name.trim().slice(0, 200) : known(config.customerName),
    email: asks.email ? typed.email.trim().slice(0, 254) : known(config.customerEmail),
    postalCode: asks.address ? typed.postalCode.trim().slice(0, 20) : known(config.customerAddress?.postalCode),
    country: asks.address ? typed.country : known(config.customerAddress?.country)?.toUpperCase(),
  };
  return Object.fromEntries(Object.entries(out).filter(([, v]) => !!v)) as VaultBilling;
}

/** What is asked: name, email, country and postal code only when the session lacks them; a subscription always asks
 * the country and postal code. */
export function vaultAsks(config: CheckoutConfig) {
  const address = config.customerAddress;
  return {
    name: !config.customerName?.trim(),
    email: !config.customerEmail?.trim(),
    address: !!config.subscription || !address?.country?.trim() || !address?.postalCode?.trim(),
  };
}
