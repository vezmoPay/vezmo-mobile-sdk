import { VezmoApi, VezmoApiError } from './api';
import {
  chargeOf,
  configFromSubscription,
  DECLINED,
  EXPIRED,
  intentIdOf,
  isPaid,
  isVault,
  payFromSubscription,
  resultFromPay,
  resultFromStatus,
  resultFromSubscriptionConfirm,
  sheetMethods,
  type Charge,
  type SheetMethods,
} from './flow';
import type {
  CheckoutConfig,
  CheckoutResult,
  NextAction,
  PaidMethod,
  PayResponse,
  QrBilling,
  QrPayment,
  VaultAnswer,
  VezmoError,
} from './types';
import {
  askAgain,
  BANK_STEP_AGAIN,
  BANK_STEP_CLOSED,
  definite,
  DEV_FIELDS_TEAM,
  devStandIn,
  freesPress,
  MAX_BANK_STEPS,
  newRequestId,
  outcomeUnknown,
  sameStep,
  type BankStepOutcome,
  type BankStepPort,
  type CardEncrypter,
  type VaultEntry,
  type VaultPress,
} from './vault';

const wait = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));
/** The asking while a bank's page is open stops (and wakes from its pause). */
type Stop = { stopped: boolean; wake?: () => void };

/** What the element can be asked to do (the native view's commands). */
export interface ElementPort {
  confirm(): void;
  resolveConfirmation(clientSecret: string | null, errorMessage?: string): void;
  clearSelection(): void;
}

/**
 * What the card flow can be asked to do: the card form, the bank step (Instant ACH), paying with what they chose,
 * answering its confirmation.
 */
export interface CardFlowPort {
  presentCard(): void;
  confirmCard(): void;
  presentBank(): void;
  confirmBank(): void;
  resolveConfirmation(clientSecret: string | null, errorMessage?: string): void;
}

/** The card from the native card form, for the sheet's own Card row (or the bank account linked for Instant ACH). */
export interface CardChoice {
  /** "•••• 4242". */
  label: string;
  /** The network's logo (PNG data URI) when the platform gives one. */
  image: string | null;
}

export type SessionPhase =
  | { name: 'loading' }
  | { name: 'ready'; error: VezmoError | null }
  | { name: 'paying' }
  /** UPI or Pix started: the buyer finishes in their bank app; we watch the session. */
  | { name: 'waiting'; method: 'upi' | 'pix'; qr: QrPayment }
  | { name: 'done'; result: CheckoutResult }
  /** The session can't be paid (expired, already paid, the business can't take payments). */
  | { name: 'closed'; result: CheckoutResult };

export interface SessionSnapshot {
  phase: SessionPhase;
  config: CheckoutConfig | null;
  /** The buyer chose to pay in their own currency. */
  payLocal: boolean;
  charge: Charge | null;
  methods: SheetMethods | null;
  /** The element has a method selected and can be paid. */
  canPay: boolean;
  /** The selected method as the element names it ("•••• 4242", "Klarna"). */
  option: string | null;
  /** The method the buyer paid with, kept for the receipt (the element clears its selection after paying). */
  paidWith: string | null;
  /** The same as Vezmo's server read it from the payment (the card's network for its logo). */
  paidMethod: PaidMethod | null;
  /** The element couldn't load (shown in the sheet with Try again). */
  elementError: string | null;
  /** Bumped by Try again: rebuilds the native element. */
  elementAttempt: number;
  /**
   * The selected way to pay: the sheet's Card row (`card`), one of the element's rows (`element`: wallets, pay-later),
   * our UPI or Pix row, or our Instant ACH row.
   */
  method: PayMethod;
  /** The card typed in the card form, kept when the buyer looks at another method and comes back. */
  card: CardChoice | null;
  /** The bank account linked in the engine's bank step for Instant ACH, kept the same way. */
  bank: CardChoice | null;
}

export type PayMethod = 'card' | 'element' | 'upi' | 'pix' | 'instantAch';

/** What the sheet and the receipt call an Instant ACH payment. */
export const INSTANT_ACH = 'Instant ACH';

const PRICE_CHANGED = 'The price in your currency just changed. Check the new amount and pay again.';
/** Vezmo's words for an app that needs an update to take card payments (the API's own, reused). */
const UPDATE_APP = 'This app needs an update to take card payments. Update the app, or pay another way.';
/** The engine failed before Vezmo was asked to take the payment: never its own words (white label; they differ by platform). */
const NOT_COMPLETED = 'Your payment couldn’t be completed. Please try again.';

/**
 * One checkout, from the session's client token (or a subscription checkout's token) to a result. The money decisions
 * are the server's: this only moves the buyer's confirmation token to Vezmo and the answer back to the element.
 */
export class CheckoutSession {
  private snapshot: SessionSnapshot = {
    phase: { name: 'loading' },
    config: null,
    payLocal: false,
    charge: null,
    methods: null,
    canPay: false,
    option: null,
    paidWith: null,
    paidMethod: null,
    elementError: null,
    elementAttempt: 0,
    method: 'element',
    card: null,
    bank: null,
  };
  private listeners = new Set<() => void>();
  private element: ElementPort | null = null;
  private cardFlow: CardFlowPort | null = null;
  /** Which native view started the payment in progress (its confirmation is answered there). */
  private confirmVia: 'element' | 'card' = 'element';
  private lastPay: PayResponse | null = null;
  private lastError: VezmoError | null = null;
  private watching: ReturnType<typeof setInterval> | null = null;
  /** A status check is on its way (the poll, Check status and the return from the bank app don't overlap). */
  private checking = false;
  private qrIntentId: string | null = null;
  /** The card form was opened by the buyer: the card it returns becomes the selection. */
  private awaitingCard = false;
  /** The bank step was opened by the buyer: the account it links becomes the selection. */
  private awaitingBank = false;
  /** Vezmo's answer when /pay itself got none (a timeout, a dropped connection) but the payment went through. */
  private recovered: CheckoutResult | null = null;
  /** The buyer asked to close and Vezmo is being asked whether a UPI or Pix payment went through. */
  private closing = false;
  /** The new card fields: the card's encryption (the sheet's vault provider), and the bank's page. */
  private encrypter: CardEncrypter | null = null;
  private bankStep: BankStepPort | null = null;
  /** The press of Pay on the new card fields that Vezmo hasn't decided yet (see VaultPress). */
  private vaultPress: VaultPress | null = null;
  /** How long the sheet waits between asks while a bank's page is open, and between tries of a payment in progress. */
  timing = {
    askGapsMs: [1500, 1500, 1500, 1500, 3000, 5000, 8000],
    askCapMs: 10_000,
    askForMs: 20 * 60_000,
    retryGapMs: 1000,
  };

  constructor(
    private readonly api: VezmoApi,
    private readonly token: string,
    private readonly returnUrl: string | null,
    /** `subscription`: the token is a subscription checkout's (cards and wallets; a first payment or a free trial). */
    private readonly kind: 'payment' | 'subscription' = 'payment',
    /** The API host this session talks to: the dev stand-in for the card vault runs against a dev host only. */
    private readonly apiHost: string | null = null,
  ) {}

  private async fetchConfig(): Promise<CheckoutConfig> {
    return this.kind === 'subscription'
      ? configFromSubscription(await this.api.subscription(this.token))
      : this.api.checkout(this.token);
  }

  // ── store ──────────────────────────────────────────────────────────────
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };
  getSnapshot = () => this.snapshot;
  private set(next: Partial<SessionSnapshot>) {
    this.snapshot = { ...this.snapshot, ...next };
    this.listeners.forEach((l) => l());
  }

  attachElement(element: ElementPort | null) {
    this.element = element;
  }

  attachCardFlow(cardFlow: CardFlowPort | null) {
    this.cardFlow = cardFlow;
  }

  // ── loading and currency ───────────────────────────────────────────────
  async load(): Promise<void> {
    try {
      const config = await this.fetchConfig();
      // The buyer's own currency is offered first when there is an offer (as on the web checkout).
      this.apply(config, !!config.localOffer);
      this.set({ phase: { name: 'ready', error: null } });
    } catch (e) {
      this.close(e);
    }
  }

  /** The buyer switched between their own currency and the price's. */
  choosePayLocal(payLocal: boolean) {
    if (!this.snapshot.config || this.snapshot.phase.name === 'paying') return;
    this.apply(this.snapshot.config, payLocal);
  }

  /** The element's selected method changed (null: nothing selected). Choosing one leaves the card, UPI or Pix. */
  setOption(option: { label: string } | null) {
    const leave = !!option && this.snapshot.method !== 'element' && this.snapshot.phase.name === 'ready';
    this.set({ canPay: !!option, option: option?.label || null, ...(leave ? { method: 'element' as const } : {}) });
  }

  /** The buyer tapped the Card row: the card already typed, or the card form to type one. */
  chooseCard() {
    if (this.snapshot.phase.name !== 'ready') return;
    if (this.snapshot.card) {
      this.element?.clearSelection();
      this.set({ method: 'card', phase: { name: 'ready', error: null } });
    } else {
      this.changeCard();
    }
  }

  /** Change (or first type) the card. */
  changeCard() {
    if (this.snapshot.phase.name !== 'ready') return;
    this.awaitingCard = true;
    this.cardFlow?.presentCard();
  }

  /** The card form reported its card (or none). One the buyer just typed becomes the selection. */
  setCard(card: CardChoice | null) {
    const chosen = !!card && this.awaitingCard && this.snapshot.phase.name === 'ready';
    if (card) this.awaitingCard = false;
    if (chosen) this.element?.clearSelection();
    this.set({ card, ...(chosen ? { method: 'card' as const, phase: { name: 'ready', error: null } } : {}) });
  }

  /** The buyer tapped the Instant ACH row: the bank account already linked, or the bank step to link one. */
  chooseBank() {
    if (this.snapshot.phase.name !== 'ready') return;
    if (this.snapshot.bank) {
      this.element?.clearSelection();
      this.set({ method: 'instantAch', phase: { name: 'ready', error: null } });
    } else {
      this.changeBank();
    }
  }

  /** Change (or first link) the bank account. */
  changeBank() {
    if (this.snapshot.phase.name !== 'ready') return;
    this.awaitingBank = true;
    this.cardFlow?.presentBank();
  }

  /** The bank step reported its account (or none). One the buyer just linked becomes the selection. */
  setBank(bank: CardChoice | null) {
    const ready = this.snapshot.phase.name === 'ready';
    const chosen = !!bank && this.awaitingBank && ready;
    if (bank) this.awaitingBank = false;
    if (chosen) this.element?.clearSelection();
    // The bank step went away (the sheet's look changed): pick again.
    const lost = !bank && this.snapshot.method === 'instantAch' && ready;
    this.set({
      bank,
      ...(chosen ? { method: 'instantAch' as const, phase: { name: 'ready' as const, error: null } } : {}),
      ...(lost ? { method: 'element' as const } : {}),
    });
  }

  /**
   * The Pay button can be pressed: a typed card on the Card row, a linked bank on the Instant ACH row, or a method chosen
   * in the element.
   */
  static canPay(s: SessionSnapshot): boolean {
    if (s.method === 'card') return !!s.card;
    if (s.method === 'instantAch') return !!s.bank;
    return s.method === 'element' ? s.canPay : false;
  }

  setElementError(message: string | null) {
    // The platform's own reason, for the app's developer (the buyer sees "Couldn't load payment options").
    if (message) console.warn(`[Vezmo] Payment options could not load: ${message}`);
    this.set({ elementError: message, ...(message ? { canPay: false } : {}) });
  }

  retryElement() {
    this.set({ elementError: null, elementAttempt: this.snapshot.elementAttempt + 1 });
  }

  private apply(config: CheckoutConfig, payLocal: boolean) {
    const charge = chargeOf(config, payLocal && !!config.localOffer);
    const methods = sheetMethods(config, charge);
    // A method that this currency doesn't offer falls back to the element.
    const current = this.snapshot.method;
    const method =
      (current === 'upi' && !methods.upi) || (current === 'pix' && !methods.pix) || (current === 'instantAch' && !methods.instantAch)
        ? 'element'
        : current;
    this.set({ config, payLocal: !!charge.localOffer, charge, methods, method });
  }

  /** UPI or Pix (the sheet's own rows) or back to the element; one method is selected at a time. */
  chooseMethod(method: PayMethod) {
    if (this.snapshot.phase.name !== 'ready') return;
    if (method !== 'element') this.element?.clearSelection();
    this.set({ method, phase: { name: 'ready', error: null } });
  }

  // ── UPI and Pix ────────────────────────────────────────────────────────
  /** Start UPI or Pix: the UPI app link or the Pix code comes back; then we watch the session until it is paid. */
  async payWithQr(method: 'upi' | 'pix', billing: QrBilling) {
    if (this.snapshot.phase.name !== 'ready') return;
    this.set({ phase: { name: 'paying' }, paidWith: method === 'upi' ? 'UPI' : 'Pix' });
    try {
      const intent = await this.api.intent(this.token, this.snapshot.charge?.localOffer ?? null);
      this.qrIntentId = intent.id;
      const qr = await this.api.startQr(method, {
        clientSecret: intent.clientSecret,
        connectedAccountId: intent.connectedAccountId,
        livemode: intent.livemode,
        returnUrl: this.api.checkoutPageUrl(this.token),
        billing,
      });
      this.set({ phase: { name: 'waiting', method, qr } });
      this.watch();
    } catch (e) {
      const err = e instanceof VezmoApiError ? e.toVezmoError() : { code: 'unknown' as const, message: DECLINED.message };
      if (err.code === 'expired' || err.code === 'already_paid') return this.close(e);
      // UPI and Pix are always in the buyer's currency: an offer that ran out is fetched again, not retried as is.
      if (e instanceof VezmoApiError && e.reason === 'local_price_changed') {
        this.refreshOffer();
        return this.set({ phase: { name: 'ready', error: { code: 'unknown', message: PRICE_CHANGED } } });
      }
      this.set({ phase: { name: 'ready', error: err } });
    }
  }

  /** The buyer gave up waiting: back to the sheet (a payment made meanwhile still settles). */
  stopWaiting() {
    this.unwatch();
    if (this.snapshot.phase.name === 'waiting') this.set({ phase: { name: 'ready', error: null } });
  }

  /** Check now (the buyer came back from their bank app). */
  async checkNow() {
    if (this.snapshot.phase.name !== 'waiting' || this.checking) return;
    this.checking = true;
    try {
      let status;
      try {
        status = await this.api.status(this.token);
      } catch {
        return;
      }
      const result = resultFromStatus(status);
      if (!result || this.snapshot.phase.name !== 'waiting') return;
      this.unwatch();
      if (result.status === 'failed') {
        this.set({ phase: { name: 'ready', error: { code: 'declined', message: 'The payment didn’t go through. Try again.' } } });
        return;
      }
      // Recorded now rather than when the webhook arrives (as the web checkout does).
      if (this.qrIntentId) await this.api.confirm(this.token, this.qrIntentId).catch(() => undefined);
      this.set({ phase: { name: 'done', result } });
    } finally {
      this.checking = false;
    }
  }

  private watch() {
    this.unwatch();
    const started = Date.now();
    this.watching = setInterval(() => {
      // A code lasts 10 minutes; stop watching a little after.
      if (Date.now() - started > 11 * 60_000) return this.stopWaiting();
      void this.checkNow();
    }, 2000);
  }

  private unwatch() {
    if (this.watching) clearInterval(this.watching);
    this.watching = null;
  }

  /** The sheet is going away. */
  dispose() {
    this.unwatch();
  }

  // ── paying ─────────────────────────────────────────────────────────────
  pay() {
    if (this.snapshot.phase.name !== 'ready' || !CheckoutSession.canPay(this.snapshot)) return;
    const method = this.snapshot.method;
    // Cards and Instant ACH are the card flow's; the rest the element's.
    const viaCard = method === 'card' || method === 'instantAch';
    if (viaCard ? !this.cardFlow : !this.element) return;
    this.lastPay = null;
    this.lastError = null;
    this.recovered = null;
    this.confirmVia = viaCard ? 'card' : 'element';
    const paidWith =
      method === 'card' ? (this.snapshot.card?.label ?? null) : method === 'instantAch' ? INSTANT_ACH : this.snapshot.option;
    this.set({ phase: { name: 'paying' }, paidWith });
    if (method === 'card') this.cardFlow!.confirmCard();
    else if (method === 'instantAch') this.cardFlow!.confirmBank();
    else this.element!.confirm();
  }

  /** An express wallet button was tapped (Apple Pay, Google Pay): its payment has started in the card flow. */
  walletStarted(wallet: string) {
    if (this.snapshot.phase.name !== 'ready') return;
    this.lastPay = null;
    this.lastError = null;
    this.recovered = null;
    this.confirmVia = 'card';
    const name = wallet === 'apple_pay' ? 'Apple Pay' : wallet === 'google_pay' ? 'Google Pay' : wallet;
    this.set({ phase: { name: 'paying' }, paidWith: name });
  }

  /** The native view that started the payment in progress. */
  private confirmer(): { resolveConfirmation(clientSecret: string | null, errorMessage?: string): void } | null {
    return this.confirmVia === 'card' ? this.cardFlow : this.element;
  }

  /** The element made a confirmation token: Vezmo prices and confirms the payment with it. */
  async onConfirmationToken(id: string) {
    const charge = this.snapshot.charge;
    try {
      const body = { confirmationToken: id, localOffer: charge?.localOffer ?? null, returnUrl: this.returnUrl };
      const res =
        this.kind === 'subscription'
          ? payFromSubscription(await this.api.subscriptionPay(this.token, body))
          : await this.api.pay(this.token, body);
      this.lastPay = res;
      if (res.method) this.set({ paidMethod: res.method });
      this.confirmer()?.resolveConfirmation(res.clientSecret ?? null, res.clientSecret ? undefined : DECLINED.message);
    } catch (e) {
      const err = e instanceof VezmoApiError ? e : null;
      // No answer (a timeout, a dropped connection): the payment may have gone through all the same. Vezmo says.
      if (err?.code === 'network') {
        const landed = await this.paidAfterNoAnswer();
        if (landed) {
          this.recovered = landed;
          this.confirmer()?.resolveConfirmation(null, '');
          return;
        }
      }
      if (err?.reason === 'local_price_changed') {
        this.lastError = { code: 'unknown', message: PRICE_CHANGED };
        this.refreshOffer();
      } else if (err?.reason === 'card_engine_changed') {
        // The business moved to the new card fields since the sheet opened: the checkout again, so the sheet shows them.
        this.lastError = { code: 'unknown', message: NOT_COMPLETED };
        this.refreshOffer();
      } else {
        this.lastError = err?.toVezmoError() ?? { code: 'unknown', message: DECLINED.message };
      }
      this.confirmer()?.resolveConfirmation(null, this.lastError.message);
      if (err && (err.code === 'expired' || err.code === 'already_paid')) this.close(err);
    }
  }

  /** The element finished: completed (maybe after 3D Secure), canceled, or failed. */
  async onConfirmResult(status: 'completed' | 'canceled' | 'failed', message: string) {
    if (this.snapshot.phase.name === 'closed') return;
    if (status === 'canceled') {
      this.set({ phase: { name: 'ready', error: null } });
      return;
    }
    if (status === 'failed') {
      // The engine gave up for want of Vezmo's answer, but the payment went through; or it failed after Vezmo had
      // already taken the payment. Either way the payment is the result, never the engine's words.
      const paid = this.recovered ?? (this.lastPay ? resultFromPay(this.lastPay) : null);
      if (paid) {
        this.set({ phase: { name: 'done', result: paid } });
        return;
      }
      const answer = this.lastError ? null : await this.afterDeviceFailure();
      if (answer && 'result' in answer) {
        this.set({ phase: { name: 'done', result: answer.result } });
        return;
      }
      // Without Vezmo's answer, the engine's words only for a payment Vezmo handed it. Not paying at all, the card
      // form couldn't open, and the native side says so in our words.
      const fallback: VezmoError = this.lastPay
        ? { code: 'declined', message: message || DECLINED.message }
        : this.snapshot.phase.name === 'paying'
          ? { code: 'unknown', message: NOT_COMPLETED }
          : { code: 'unknown', message: message || NOT_COMPLETED };
      const error = this.lastError ?? answer?.error ?? fallback;
      this.set({ phase: { name: 'ready', error } });
      return;
    }
    // Completed. A payment our server already recorded is done; one finished on the device (3D Secure, a redirect)
    // is recorded now, then read back.
    const fromPay = this.lastPay ? resultFromPay(this.lastPay) : null;
    if (fromPay) {
      this.set({ phase: { name: 'done', result: fromPay } });
      return;
    }
    const intentId = intentIdOf(this.lastPay?.clientSecret);
    if (this.kind === 'subscription') {
      this.set({ phase: { name: 'done', result: await this.startedSubscription(intentId) } });
      return;
    }
    try {
      if (intentId) await this.api.confirm(this.token, intentId);
    } catch {
      /* the webhook records it either way; the status below is the answer */
    }
    this.set({ phase: { name: 'done', result: await this.settledResult() } });
  }

  /** The buyer's currency offer no longer holds: fetch the new one; the buyer sees the new amount before paying again. */
  private refreshOffer() {
    this.fetchConfig()
      .then((config) => this.apply(config, this.snapshot.payLocal))
      .catch(() => undefined);
  }

  /**
   * A payment Vezmo handed to the device (3D Secure, a redirect) that then failed there: Vezmo has the answer. A step
   * lost on the device can still have gone through (a bank app that came back late): then that is the result, as on
   * iOS and Android. Otherwise Vezmo's own words for the decline (the platforms word it differently), recorded now.
   * Null when Vezmo has no answer.
   */
  private async afterDeviceFailure(): Promise<{ result: CheckoutResult } | { error: VezmoError } | null> {
    const intentId = this.lastPay?.state === 'requires_action' ? intentIdOf(this.lastPay.clientSecret) : null;
    if (!intentId) return null;
    try {
      if (this.kind === 'subscription') {
        // Answers only when the subscription started (paid, or the trial's card saved); anything else is a 400.
        return { result: resultFromSubscriptionConfirm(await this.api.subscriptionConfirm(this.token, intentId)) };
      }
      const now = await this.api
        .status(this.token)
        .then(resultFromStatus)
        .catch(() => null);
      if (now && now.status !== 'failed') return { result: now };
      // Answers only when the payment went through or is on its way; a decline is a 400 in our words.
      await this.api.confirm(this.token, intentId);
      return { result: await this.settledResult() };
    } catch (e) {
      return e instanceof VezmoApiError && e.code === 'declined' ? { error: e.toVezmoError() } : null;
    }
  }

  /** A subscription started on the device (after 3D Secure): Vezmo records it and says how it stands. */
  private async startedSubscription(intentId: string | null): Promise<CheckoutResult> {
    const ref = this.snapshot.config?.subscription?.ref ?? '';
    try {
      if (intentId) return resultFromSubscriptionConfirm(await this.api.subscriptionConfirm(this.token, intentId));
    } catch {
      /* recorded from the processor's notice instead; the merchant's webhook tells them */
    }
    return { status: 'processing', paymentId: null, subscription: { ref, status: 'incomplete' } };
  }

  /**
   * /pay got no answer: whether the payment went through anyway, from the session's status (a subscription: whether it
   * is set up). A few tries while the connection comes back; null when Vezmo says it didn't, or can't be reached (the
   * buyer sees the network error and can pay again: Vezmo never charges a session twice).
   */
  private async paidAfterNoAnswer(): Promise<CheckoutResult | null> {
    for (let attempt = 0; attempt < 3; attempt++) {
      if (attempt > 0) await new Promise((r) => setTimeout(r, 1500));
      try {
        if (this.kind === 'subscription') {
          const view = await this.api.subscription(this.token);
          // The new card fields: a payment under way (Vezmo says so) has started; the webhook says how it ends.
          if (isVault(this.snapshot.config) && view?.paymentPending) {
            const ref = this.snapshot.config?.subscription?.ref ?? '';
            return { status: 'processing', paymentId: null, subscription: { ref, status: 'incomplete' } };
          }
          return null; // still open: not started
        }
        const result = resultFromStatus(await this.api.status(this.token));
        return isPaid(result) ? result : null;
      } catch (e) {
        if (e instanceof VezmoApiError && e.code === 'network') continue;
        if (this.kind === 'subscription' && e instanceof VezmoApiError && e.code === 'already_paid') {
          // Started; the webhook says how (trialing or active).
          const ref = this.snapshot.config?.subscription?.ref ?? '';
          return { status: 'processing', paymentId: null, subscription: { ref, status: 'incomplete' } };
        }
        return null;
      }
    }
    return null;
  }

  /** The session's state, polled briefly while the server catches up with a payment just made. */
  private async settledResult(): Promise<CheckoutResult> {
    for (let i = 0; i < 5; i++) {
      try {
        const result = resultFromStatus(await this.api.status(this.token));
        if (result) return result;
      } catch {
        /* retry */
      }
      await new Promise((r) => setTimeout(r, 1500));
    }
    // Paid on the device and not yet visible: the webhook will tell the merchant's server.
    return { status: 'processing', paymentId: this.snapshot.config?.paymentId ?? '' };
  }

  // ── closing ────────────────────────────────────────────────────────────
  // ── the new card fields ────────────────────────────────────────────────
  attachEncrypter(encrypter: CardEncrypter | null) {
    this.encrypter = encrypter;
  }

  attachBankStep(bankStep: BankStepPort | null) {
    this.bankStep = bankStep;
  }

  /**
   * The new card fields can't be drawn in this app (their native code isn't in it: a JavaScript update without a new
   * build): before any press, the sheet ends as not available, in Vezmo's words for an app to update.
   */
  vaultUnavailable() {
    if (this.snapshot.phase.name !== 'ready' || this.vaultPress) return;
    this.set({ phase: { name: 'closed', result: { status: 'failed', error: { code: 'not_available', message: UPDATE_APP } } } });
  }

  /** The press is decided: the next one is a new payment. */
  private vaultDecided() {
    this.vaultPress = null;
  }

  /**
   * Pay with the new card fields: the card encrypted on the phone, Vezmo prices and pays it, the bank's step(s) in our
   * web view with Vezmo asked after each, at most three. A press Vezmo never answered goes first, as it was: only a
   * decided failure frees the card just typed.
   */
  async payVault(entry: VaultEntry): Promise<void> {
    const config = this.snapshot.config;
    if (this.snapshot.phase.name !== 'ready' || !isVault(config)) return;
    this.set({ phase: { name: 'paying' } });
    let answer: VaultAnswer | null = null;
    const held = this.vaultPress;
    if (held) {
      this.showPaying(held);
      try {
        answer = await this.send(held);
        entry.wipe();
      } catch (e) {
        if (!(e instanceof VezmoApiError) || !freesPress(e)) {
          entry.wipe();
          return this.vaultRefused(e);
        }
        this.vaultDecided();
      }
    }
    if (!answer) {
      const press = await this.newPress(entry);
      if (!press) return this.vaultReady({ code: 'unknown', message: NOT_COMPLETED });
      this.vaultPress = press;
      this.showPaying(press);
      try {
        answer = await this.send(press);
      } catch (e) {
        return this.vaultRefused(e);
      }
    }
    if (!answer) return;
    let current: VaultAnswer = answer;
    let steps = 0;
    while (current.state === 'requires_action') {
      const rp = current.routedPaymentId;
      const step = current.nextAction;
      if (!rp || !step) break;
      // The payment stays open at Vezmo: the next press picks it up again (the same press).
      if (steps >= MAX_BANK_STEPS) return this.vaultReady({ code: 'declined', message: BANK_STEP_AGAIN });
      steps++;
      // ponytail: the vault's own 3D Secure has no native SDK and no page of ours to open yet; Vezmo never hands an app
      // one (api#3504). Add a web page for `authenticate` if that ever changes.
      if (step.type !== 'bank_step' || !step.url || !this.bankStep) {
        return this.vaultReady({ code: 'unknown', message: NOT_COMPLETED });
      }
      const raced = await this.bankStepRace(this.bankStep, step.url, steps > 1, rp, step);
      if ('answer' in raced) {
        current = raced.answer;
        continue;
      }
      if ('refusal' in raced) return this.vaultRefused(raced.refusal);
      try {
        current = await this.retryingInProgress(() => this.confirmVaultAnswer(rp));
      } catch (e) {
        // Not about the card (the network, our server): the payment may be taken; Vezmo finishes it either way.
        if (!(e instanceof VezmoApiError) || !definite(e)) return this.vaultSettled();
        return this.vaultRefused(e);
      }
      if (raced.outcome === 'closed' && current.state === 'requires_action') {
        return this.vaultReady({ code: 'unknown', message: BANK_STEP_CLOSED });
      }
    }
    return this.vaultFinish(current);
  }

  /** The card from the form, encrypted, as a new press. The plaintext is dropped right after, whatever happens. */
  private async newPress(entry: VaultEntry): Promise<VaultPress | null> {
    try {
      // The dev API's fake card fields: the dev stand-in (refused off a dev host), never the vault's SDK.
      const fake = this.snapshot.config?.cardFields?.teamId === DEV_FIELDS_TEAM;
      const encrypter = fake ? devStandIn(this.apiHost) : this.encrypter;
      if (!encrypter) throw new Error('no encrypter');
      const number = await encrypter(entry.number);
      const cvc = await encrypter(entry.cvc);
      if (!number.startsWith('ev:') || !cvc.startsWith('ev:')) throw new Error('not encrypted');
      return {
        id: newRequestId(),
        card: { number, cvc, expMonth: entry.expMonth, expYear: entry.expYear },
        billing: entry.billing,
        last4: entry.last4,
        brand: entry.brand === 'other' ? null : entry.brand,
      };
    } catch {
      return null;
    } finally {
      entry.wipe();
    }
  }

  private showPaying(press: VaultPress) {
    this.set({
      paidWith: `•••• ${press.last4}`,
      paidMethod: { type: 'card', brand: press.brand, last4: press.last4, wallet: null },
    });
  }

  /**
   * …/pay with this press. A 409 naming this card's payment already open (its bank step left earlier) carries on with
   * that payment through …/confirm.
   */
  private async send(press: VaultPress): Promise<VaultAnswer> {
    try {
      return await this.retryingInProgress(
        () =>
          this.api.payVault(
            this.token,
            { card: press.card, billing: press.billing, clientRequestId: press.id },
            this.kind === 'subscription',
          ),
        true,
      );
    } catch (e) {
      const open = e instanceof VezmoApiError && e.reason === 'payment_in_progress' ? e.routedPaymentId : null;
      if (!open) throw e;
      return this.retryingInProgress(() => this.confirmVaultAnswer(open));
    }
  }

  /**
   * The bank's page and Vezmo, raced: while the page is open Vezmo is asked on a gentle backoff, so a bank page that
   * never sends the buyer back still ends. Whichever decides first wins; the page closes either way.
   */
  private async bankStepRace(
    port: BankStepPort,
    url: string,
    again: boolean,
    rp: string,
    step: NextAction,
  ): Promise<{ outcome: BankStepOutcome } | { answer: VaultAnswer } | { refusal: unknown }> {
    const stop: Stop = { stopped: false };
    const page = port.open(url, again).then((outcome) => ({ outcome }));
    const asked = this.askWhileOpen(rp, step, stop);
    try {
      type Raced = { outcome: BankStepOutcome } | { answer: VaultAnswer } | { refusal: unknown };
      return await Promise.race<Raced>([page, asked.then((a): Raced | Promise<Raced> => a ?? page)]);
    } finally {
      stop.stopped = true;
      stop.wake?.();
      port.close();
    }
  }

  /** Vezmo asked while the bank's page is open; null: nothing decided (the page's end decides). */
  private async askWhileOpen(rp: string, step: NextAction, stop: Stop) {
    let waited = 0;
    for (let i = 0; waited < this.timing.askForMs && !stop.stopped; i++) {
      const gap = this.timing.askGapsMs[i] ?? this.timing.askCapMs;
      await new Promise<void>((r) => {
        const t = setTimeout(r, gap);
        stop.wake = () => {
          clearTimeout(t);
          r();
        };
      });
      waited += Math.max(gap, 1);
      if (stop.stopped) return null;
      try {
        const a = await this.confirmVaultAnswer(rp);
        if (stop.stopped) return null;
        const still = a.state === 'processing' || (a.state === 'requires_action' && sameStep(a.nextAction, step));
        if (!still) return { answer: a };
      } catch (e) {
        if (stop.stopped) return null;
        if (e instanceof VezmoApiError && definite(e)) return { refusal: e };
        if (e instanceof VezmoApiError && !askAgain(e)) return null;
      }
    }
    return null;
  }

  /** …/confirm; `already_paid` there is this checkout paid (by this payment). */
  private async confirmVaultAnswer(rp: string): Promise<VaultAnswer> {
    try {
      return await this.api.confirmVault(this.token, rp, this.kind === 'subscription');
    } catch (e) {
      if (e instanceof VezmoApiError && e.reason === 'already_paid') return { state: 'succeeded', routedPaymentId: rp };
      // The business moved meanwhile: this payment is still Vezmo's to finish, never a reason to pay again.
      if (e instanceof VezmoApiError && e.reason === 'card_engine_changed') return { state: 'processing', routedPaymentId: rp };
      throw e;
    }
  }

  /**
   * A call asked again a few times (a second apart) while Vezmo holds the payment for a moment. `adoptNamed` (…/pay): a
   * 409 naming an open payment is answered by that payment instead (the caller follows it).
   */
  private async retryingInProgress<T>(call: () => Promise<T>, adoptNamed = false): Promise<T> {
    for (let tries = 0; ; tries++) {
      try {
        return await call();
      } catch (e) {
        if (!(e instanceof VezmoApiError) || e.reason !== 'payment_in_progress' || (adoptNamed && e.routedPaymentId) || tries >= 4)
          throw e;
        await wait(this.timing.retryGapMs);
      }
    }
  }

  /** The payment is decided (or still being decided): the result. */
  private async vaultFinish(answer: VaultAnswer): Promise<void> {
    const config = this.snapshot.config;
    if (answer.state === 'succeeded') {
      this.vaultDecided();
      if (this.kind === 'subscription') {
        const sub = answer.payment ?? {};
        const ref = sub.subscriptionRef ?? config?.subscription?.ref ?? '';
        const status = (sub.status ?? 'active').toLowerCase();
        return this.set({
          phase: {
            name: 'done',
            result: {
              status: 'succeeded',
              paymentId: answer.paymentId ?? sub.paymentId ?? null,
              transactionId: answer.transactionId ?? sub.transactionId ?? null,
              subscription: { ref, status: status === 'trialing' ? 'trialing' : status === 'active' ? 'active' : 'incomplete' },
            },
          },
        });
      }
      return this.set({
        phase: {
          name: 'done',
          result: { status: 'succeeded', paymentId: answer.paymentId ?? config?.paymentId ?? null, transactionId: answer.transactionId ?? null },
        },
      });
    }
    if (answer.state === 'processing') {
      this.vaultDecided();
      return this.vaultSettled();
    }
    // Not decided (an answer it couldn't read): the next press asks about the same payment.
    this.vaultReady({ code: 'unknown', message: NOT_COMPLETED });
  }

  /** Paid, money on its way, or not known yet: the session's state for a moment, else processing (the webhook says). */
  private async vaultSettled(): Promise<void> {
    if (this.kind === 'subscription') {
      const ref = this.snapshot.config?.subscription?.ref ?? '';
      return this.set({ phase: { name: 'done', result: { status: 'processing', paymentId: null, subscription: { ref, status: 'incomplete' } } } });
    }
    const result = await this.settledResult();
    // A decline seen here was decided after Pay: the buyer may try again, with a new payment.
    if (result.status === 'failed') {
      this.vaultDecided();
      return this.vaultReady(result.error);
    }
    this.set({ phase: { name: 'done', result } });
  }

  /** Vezmo refused the press (or never answered it): the sheet says why, in Vezmo's words. */
  private async vaultRefused(e: unknown): Promise<void> {
    if (!(e instanceof VezmoApiError)) return this.vaultReady({ code: 'unknown', message: NOT_COMPLETED });
    if (e.reason === 'already_paid') {
      this.vaultDecided();
      return this.close(e);
    }
    if (e.reason === 'card_engine_changed') {
      // The business's card form changed since the sheet opened: the new one, then the buyer pays again.
      this.vaultDecided();
      try {
        this.apply(await this.fetchConfig(), false);
      } catch {
        /* the next press says so */
      }
      return this.vaultReady({ code: 'unknown', message: NOT_COMPLETED });
    }
    // Still being decided: the same press may be sent again (kept id).
    if (e.reason === 'payment_in_progress') return this.vaultReady(e.toVezmoError());
    if (e.code === 'expired') return this.close(e);
    // No answer to trust: the payment may have gone through. Vezmo says; else the same press may be sent again.
    if (outcomeUnknown(e)) {
      const paid = await this.paidAfterNoAnswer();
      if (paid) {
        this.vaultDecided();
        return this.set({ phase: { name: 'done', result: paid } });
      }
      return this.vaultReady(e.code === 'network' ? e.toVezmoError() : { code: 'unknown', message: NOT_COMPLETED });
    }
    this.vaultDecided();
    // `card_changed` and other refusals: start Pay again.
    this.vaultReady(e.reason === 'card_changed' ? { code: 'unknown', message: NOT_COMPLETED } : e.toVezmoError());
  }

  private vaultReady(error: VezmoError) {
    this.set({ phase: { name: 'ready', error }, paidMethod: null });
  }

  /**
   * The buyer closed the sheet. A UPI or Pix payment started here may still go through in their bank app, so Vezmo is
   * asked first. Paid: the sheet shows the receipt and stays open (null). Still waiting on the bank app: `processing`
   * (the webhook says how it ends). Otherwise `canceled`.
   */
  async closeRequested(): Promise<CheckoutResult | null> {
    // A card press Vezmo hasn't decided may still go through: `processing` (the webhook says how it ends), never
    // `canceled`.
    if (this.vaultPress && this.snapshot.phase.name === 'ready') {
      const config = this.snapshot.config;
      return this.kind === 'subscription'
        ? { status: 'processing', paymentId: null, subscription: { ref: config?.subscription?.ref ?? '', status: 'incomplete' } }
        : { status: 'processing', paymentId: config?.paymentId ?? null };
    }
    const phase = this.snapshot.phase.name;
    if (!this.qrIntentId || (phase !== 'ready' && phase !== 'waiting')) return { status: 'canceled' };
    // A second tap while Vezmo is asked waits for the first.
    if (this.closing) return null;
    this.closing = true;
    try {
      const waiting = phase === 'waiting';
      this.unwatch();
      const result = await this.statusSoon().then((s) => (s ? resultFromStatus(s) : null));
      if (result) {
        if (!isPaid(result)) return { status: 'canceled' };
        await this.api.confirm(this.token, this.qrIntentId).catch(() => undefined);
        this.set({ phase: { name: 'done', result } });
        return null;
      }
      // No verdict yet: the buyer can still pay in their bank app (or Vezmo couldn't be reached).
      return waiting ? { status: 'processing', paymentId: this.snapshot.config?.paymentId ?? null } : { status: 'canceled' };
    } finally {
      this.closing = false;
    }
  }

  /** The session's status, or null when it takes more than a few seconds (the buyer is waiting for the sheet to close). */
  private statusSoon() {
    let timer: ReturnType<typeof setTimeout> | undefined;
    return Promise.race([
      this.api.status(this.token).catch(() => null),
      new Promise<null>((resolve) => {
        timer = setTimeout(() => resolve(null), 5000);
      }),
    ]).finally(() => clearTimeout(timer));
  }

  private close(e: unknown) {
    const err = e instanceof VezmoApiError ? e.toVezmoError() : { code: 'network' as const, message: 'Check your connection and try again.' };
    const error: VezmoError = err.code === 'expired' ? EXPIRED : err;
    this.set({ phase: { name: 'closed', result: { status: 'failed', error } } });
  }
}
