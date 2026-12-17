import { beforeEach, describe, expect, it, jest } from '@jest/globals';
import { VezmoApi, VezmoApiError } from '../api';
import { CheckoutSession } from '../CheckoutSession';
import { configFromSubscription } from '../flow';
import { SDK_VERSION } from '../version';
import type { CheckoutConfig, SubscriptionView, VaultAnswer } from '../types';
import {
  BANK_STEP_AGAIN,
  billingOf,
  vaultAsks,
  BANK_STEP_CLOSED,
  CARD_WORDS,
  cardBrand,
  cardProblem,
  formatExpiry,
  formatNumber,
  hostOf,
  isBankStepReturn,
  isDevHost,
  isEmail,
  luhn,
  VaultEntry,
  type BankStepOutcome,
} from '../vault';

const NOT_COMPLETED = 'Your payment couldn’t be completed. Please try again.';
const NOW = new Date(2026, 11, 16);

const vaultConfig: CheckoutConfig = {
  publishableKey: null,
  connectedAccountId: null,
  livemode: false,
  amount: 49,
  amountMinor: 4900,
  currency: 'USD',
  title: 'Order',
  merchantName: 'ONE HUE LLC',
  enabledMethods: { card: true },
  bankSupported: false,
  customerName: 'Avery Example',
  customerEmail: 'avery@example.com',
  theme: null,
  paymentId: 'pay_1',
  localOffer: null,
  appReturnUrl: null,
  cardEngine: 'vault',
  // A vault app's ids (the vault's own SDK encrypts for them; here the test encrypter). The dev API's fake ones: FAKE_IDS.
  cardFields: { teamId: 'team_sandbox', appId: 'app_sandbox_test' },
  customerAddress: { postalCode: '10001', country: 'US' },
};

const entry = () => new VaultEntry('4242424242424242', 12, 2030, '123', {});
const PAID: VaultAnswer = { state: 'succeeded', routedPaymentId: 'rp_1', paymentId: 'pay_1', transactionId: 'VT1' };
const bankStep = (url = 'https://bank.example/3ds?sig=1'): VaultAnswer => ({
  state: 'requires_action',
  routedPaymentId: 'rp_1',
  nextAction: { type: 'bank_step', url },
});

describe('the card checks', () => {
  it('checks the card as the web checkout does', () => {
    expect(luhn('4242424242424242')).toBe(true);
    expect(luhn('4242424242424241')).toBe(false);
    expect(formatNumber('4242424242424242')).toBe('4242 4242 4242 4242');
    expect(formatNumber('3782 8224 6310 0051 9')).toBe('3782 822463 10005');
    expect(formatExpiry('1230')).toBe('12 / 30');
    expect(formatExpiry('4')).toBe('04');
    expect(cardBrand('5555555555554444')).toBe('mastercard');
    expect(cardBrand('6011111111111117')).toBe('discover');
    const problem = (n: string, e = '12 / 30', c = '123') => cardProblem(n, e, c, NOW);
    expect(problem('4242 4242 4242 4242')).toBeNull();
    expect(problem('4242 4242')).toBe(CARD_WORDS.numberIncomplete);
    expect(problem('4242 4242 4242 4241')).toBe(CARD_WORDS.numberInvalid);
    expect(problem('4242424242424242', '12 / ')).toBe(CARD_WORDS.expiryIncomplete);
    expect(problem('4242424242424242', '11 / 26')).toBe(CARD_WORDS.expiryPast);
    expect(problem('4242424242424242', '12 / 26')).toBeNull();
    expect(problem('4242424242424242', '12 / 30', '12')).toBe(CARD_WORDS.cvcIncomplete);
    expect(problem('378282246310005', '12 / 30', '123')).toBe(CARD_WORDS.cvcIncomplete);
    expect(problem('378282246310005', '12 / 30', '1234')).toBeNull();
  });

  it('the card never prints itself', () => {
    expect(String(entry())).toBe('VaultEntry(•••• 4242)');
    expect(JSON.stringify({ entry: entry() })).not.toContain('4242424242424242');
  });

  it('asks only what the session lacks, and sends the session’s own otherwise', () => {
    const typed = { name: 'Typed Name', email: 'typed@example.com', postalCode: 'SW1A 1AA', country: 'GB' };
    expect(vaultAsks(vaultConfig)).toEqual({ name: false, email: false, address: false });
    // A subscription's pay takes no fallback: the session's own go with it.
    expect(billingOf(vaultConfig, vaultAsks(vaultConfig), typed)).toEqual({
      name: 'Avery Example',
      email: 'avery@example.com',
      postalCode: '10001',
      country: 'US',
    });
    const bare = { ...vaultConfig, customerName: null, customerEmail: ' ', customerAddress: null };
    expect(vaultAsks(bare)).toEqual({ name: true, email: true, address: true });
    expect(billingOf(bare, vaultAsks(bare), typed)).toEqual(typed);
    expect(vaultAsks({ ...vaultConfig, subscription: { mode: 'payment' } as any }).address).toBe(true);
  });

  it('an email is checked for its shape, not just an @', () => {
    expect(isEmail('avery@example.com')).toBe(true);
    expect(isEmail("o'neil+pay@mail.example.co.uk")).toBe(true);
    for (const bad of ['@', 'a@', '@example.com', 'avery@example', 'avery@@example.com', 'avery example@example.com', 'avery@example.c'])
      expect(isEmail(bad)).toBe(false);
  });

  it("the bank step ends on Vezmo's return page", () => {
    expect(isBankStepReturn('https://user.dev.vezmo.com/pay/return?s=t&rp=rp_1')).toBe(true);
    expect(isBankStepReturn('https://user.vezmo.com/pay/return/')).toBe(true);
    expect(isBankStepReturn('https://bank.example/3ds')).toBe(false);
    expect(isBankStepReturn('acme://pay/return')).toBe(false);
    expect(isBankStepReturn(null)).toBe(false);
  });
});

describe('VezmoApi on the new card fields', () => {
  const ok = (data: unknown) => ({ ok: true, status: 201, json: async () => ({ success: true, data }) }) as unknown as Response;
  const fail = (status: number, body: unknown) => ({ ok: false, status, json: async () => body }) as unknown as Response;

  it('says this build draws the new card fields', async () => {
    expect(SDK_VERSION).toBe('0.2.0');
    const fetchImpl = jest.fn<typeof fetch>().mockResolvedValue(ok({ state: 'processing', routedPaymentId: 'rp_1' }));
    await new VezmoApi('https://api.test/v1', 'ios', fetchImpl).confirmVault('t', 'rp_1');
    const [url, init] = fetchImpl.mock.calls[0]!;
    expect(url).toBe('https://api.test/v1/secure-payments/t/confirm');
    expect((init?.headers as Record<string, string>)['Vezmo-SDK']).toBe('react-native/0.2.0');
    expect(JSON.parse(init?.body as string)).toEqual({ routedPaymentId: 'rp_1', integration: 'ios' });
  });

  it('pays the encrypted card with who pays and the press id; a subscription on its own routes', async () => {
    const fetchImpl = jest.fn<typeof fetch>().mockResolvedValue(ok(bankStep()));
    const api = new VezmoApi('https://api.test/v1', 'android', fetchImpl);
    const card = { number: 'ev:test:num', cvc: 'ev:test:cvc', expMonth: 12, expYear: 2030 };
    const a = await api.payVault('tok', { card, billing: { postalCode: '10001', country: 'US' }, clientRequestId: 'id-1' });
    expect(a.nextAction).toEqual({ type: 'bank_step', url: 'https://bank.example/3ds?sig=1' });
    const [url, init] = fetchImpl.mock.calls[0]!;
    expect(url).toBe('https://api.test/v1/secure-payments/tok/pay');
    expect(JSON.parse(init?.body as string)).toEqual({
      integration: 'android',
      card,
      billing: { postalCode: '10001', country: 'US' },
      clientRequestId: 'id-1',
    });
    await api.payVault('sub', { card, billing: {}, clientRequestId: 'id-2' }, true);
    await api.confirmVault('sub', 'rp_2', true);
    expect(fetchImpl.mock.calls[1]![0]).toBe('https://api.test/v1/subscription-checkout/sub/pay');
    expect(fetchImpl.mock.calls[2]![0]).toBe('https://api.test/v1/subscription-checkout/sub/confirm');
    expect(JSON.parse(fetchImpl.mock.calls[2]![1]?.body as string)).toEqual({ routedPaymentId: 'rp_2' });
  });

  it('reads a 409 as already paid only when Vezmo says so', async () => {
    const answer = async (body: unknown) => {
      const fetchImpl = jest.fn<typeof fetch>().mockResolvedValue(fail(409, body));
      try {
        await new VezmoApi('https://api.test/v1', 'ios', fetchImpl).status('t');
      } catch (e) {
        return (e as VezmoApiError).code;
      }
      return null;
    };
    expect(await answer({ errors: [{ code: 'already_paid', message: 'This payment has already been made.' }] })).toBe('already_paid');
    expect(await answer({ errors: [{ code: 'payment_in_progress', message: 'x' }] })).toBe('unknown');
    expect(await answer({ errors: [{ code: 'card_engine_changed', message: 'x' }] })).toBe('unknown');
    expect(await answer({ message: 'This payment is already being processed.' })).toBe('unknown');
  });
});

const FAKE_IDS = { teamId: 'team_fake', appId: 'app_fake_test' };

function setup(
  config: CheckoutConfig = vaultConfig,
  kind: 'payment' | 'subscription' = 'payment',
  apiHost: string | null = null,
) {
  const api = {
    checkout: jest.fn<any>().mockResolvedValue(config),
    subscription: jest.fn<any>(),
    status: jest.fn<any>().mockResolvedValue({ state: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1', livemode: false }),
    payVault: jest.fn<any>().mockResolvedValue(PAID),
    confirmVault: jest.fn<any>().mockResolvedValue(PAID),
    pay: jest.fn<any>(),
  };
  let n = 0;
  const encrypter = jest.fn(async (_value: string) => `ev:test:${++n}`);
  const bank = {
    outcomes: [] as BankStepOutcome[],
    waits: false,
    opened: [] as Array<[string, boolean]>,
    closes: 0,
    pending: null as ((o: BankStepOutcome) => void) | null,
    open(url: string, again: boolean) {
      this.opened.push([url, again]);
      if (this.waits) return new Promise<BankStepOutcome>((r) => (this.pending = r));
      return Promise.resolve(this.outcomes.shift() ?? 'done');
    },
    close() {
      this.closes++;
      this.pending?.('closed');
      this.pending = null;
    },
  };
  const session = new CheckoutSession(api as any, 'tok', null, kind, apiHost);
  session.attachEncrypter(encrypter);
  session.attachBankStep(bank);
  session.timing = { askGapsMs: [60_000], askCapMs: 60_000, askForMs: 20 * 60_000, retryGapMs: 0 };
  return { api, encrypter, bank, session, snap: () => session.getSnapshot() };
}

describe("today's card form when the business moved meanwhile", () => {
  it('card_engine_changed loads the checkout again: the sheet shows the new card fields', async () => {
    const legacy = { ...vaultConfig, cardEngine: 'legacy' as const, cardFields: null, publishableKey: 'pk_test_x' };
    const t = setup(legacy);
    await t.session.load();
    const element = { confirm: jest.fn(), resolveConfirmation: jest.fn(), clearSelection: jest.fn() };
    t.session.attachElement(element);
    t.api.checkout.mockResolvedValue(vaultConfig);
    t.api.pay.mockRejectedValue(new VezmoApiError('unknown', 'Reload this page and try again.', 409, 'card_engine_changed'));
    t.session.setOption({ label: 'Klarna' });
    t.session.pay();
    await t.session.onConfirmationToken('ctoken_1');
    await new Promise((r) => setTimeout(r, 0));
    expect(element.resolveConfirmation).toHaveBeenCalledWith(null, NOT_COMPLETED);
    expect(t.snap().config?.cardEngine).toBe('vault');
    expect(t.snap().phase.name).not.toBe('closed');
  });
});

describe('CheckoutSession on the new card fields', () => {
  let t: ReturnType<typeof setup>;
  beforeEach(async () => {
    t = setup();
    await t.session.load();
  });

  it('pays the encrypted card only and shows the receipt', async () => {
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
    const [token, body, subscription] = t.api.payVault.mock.calls[0] as [string, any, boolean];
    expect(token).toBe('tok');
    expect(subscription).toBe(false);
    expect(body.card).toEqual({ number: 'ev:test:1', cvc: 'ev:test:2', expMonth: 12, expYear: 2030 });
    expect(body.billing).toEqual({});
    expect(body.clientRequestId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    // No raw card number or security code anywhere in what was sent.
    expect(JSON.stringify(body)).not.toMatch(/4242424242424242|"123"/);
    expect(t.snap().paidMethod).toEqual({ type: 'card', brand: 'visa', last4: '4242', wallet: null });
    expect(t.api.pay).not.toHaveBeenCalled();
  });

  it('sends the same press id again only after an answer that never came', async () => {
    t.api.status.mockResolvedValue({ state: 'open', paymentId: 'pay_1', transactionId: null, livemode: false });
    t.api.payVault
      .mockRejectedValueOnce(new VezmoApiError('network', 'Check your connection and try again.', null))
      .mockRejectedValueOnce(new VezmoApiError('declined', 'Your card was declined.', 400, 'card_declined'));
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'network', message: 'Check your connection and try again.' } });
    // Pay again: the unanswered press goes first, exactly as it was; its decline frees the card just typed.
    const typed = entry();
    await t.session.payVault(typed);
    expect(t.snap().phase.name).toBe('done');
    const ids = t.api.payVault.mock.calls.map((c: any[]) => c[1].clientRequestId);
    expect(ids).toHaveLength(3);
    expect(ids[0]).toBe(ids[1]);
    expect(ids[2]).not.toBe(ids[1]);
    // The retry sends the very same encrypted card (Vezmo knows a press by it); a new press encrypts anew.
    const cards = t.api.payVault.mock.calls.map((c: any[]) => c[1].card.number);
    expect(cards[0]).toBe(cards[1]);
    expect(cards[2]).not.toBe(cards[1]);
    expect(t.encrypter).toHaveBeenCalledTimes(4);
    // Only the encrypted card is kept: the one typed is gone once sent.
    expect([typed.number, typed.cvc]).toEqual(['', '']);
  });

  it("this card's payment already open (409 with its id): picked up through …/confirm", async () => {
    t.api.payVault.mockRejectedValue(
      new VezmoApiError('unknown', 'Another payment for this is starting. Try again in a moment.', 409, 'payment_in_progress', 'rp_open'),
    );
    t.api.confirmVault.mockResolvedValueOnce(bankStep()).mockResolvedValue(PAID);
    await t.session.payVault(entry());
    // Never asked again as "in progress": the open payment is the answer.
    expect(t.api.payVault).toHaveBeenCalledTimes(1);
    expect(t.api.confirmVault.mock.calls[0]).toEqual(['tok', 'rp_open', false]);
    expect(t.bank.opened).toHaveLength(1);
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('another card after an unanswered press: that press goes first', async () => {
    t.api.status.mockResolvedValue({ state: 'open', paymentId: 'pay_1', transactionId: null, livemode: false });
    t.api.payVault.mockRejectedValueOnce(new VezmoApiError('network', 'Check your connection and try again.', null));
    await t.session.payVault(entry());
    // The buyer types another card: the first press is still Vezmo's to decide, so it goes again (and is paid).
    const other = new VaultEntry('5555555555554444', 12, 2030, '123', {});
    await t.session.payVault(other);
    const [first, second] = t.api.payVault.mock.calls.map((c: any[]) => c[1]);
    expect(t.api.payVault).toHaveBeenCalledTimes(2);
    expect(second.clientRequestId).toBe(first.clientRequestId);
    expect(second.card).toEqual(first.card);
    expect(t.encrypter).toHaveBeenCalledTimes(2);
    expect(other.number).toBe('');
    expect(t.snap().paidMethod).toEqual({ type: 'card', brand: 'visa', last4: '4242', wallet: null });
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('closing with an unanswered press is processing, never canceled', async () => {
    t.api.status.mockResolvedValue({ state: 'open', paymentId: 'pay_1', transactionId: null, livemode: false });
    t.api.payVault.mockRejectedValue(new VezmoApiError('unknown', 'Something went wrong. Please try again.', 503));
    await t.session.payVault(entry());
    expect(t.snap().phase.name).toBe('ready');
    expect(await t.session.closeRequested()).toEqual({ status: 'processing', paymentId: 'pay_1' });
  });

  it('confirm saying the card form changed is still this payment', async () => {
    t.api.payVault.mockResolvedValue(bankStep());
    t.api.confirmVault.mockRejectedValue(new VezmoApiError('unknown', 'Reload this page and try again.', 409, 'card_engine_changed'));
    await t.session.payVault(entry());
    // Read from the session (still Vezmo's to finish), never the old card form loaded again.
    expect(t.api.checkout).toHaveBeenCalledTimes(1);
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('confirm naming the payment in progress is asked again', async () => {
    t.api.payVault.mockResolvedValue(bankStep());
    t.api.confirmVault
      .mockRejectedValueOnce(new VezmoApiError('unknown', 'Busy.', 409, 'payment_in_progress', 'rp_1'))
      .mockRejectedValueOnce(new VezmoApiError('declined', 'Your card was declined.', 400, 'card_declined'));
    await t.session.payVault(entry());
    expect(t.api.confirmVault).toHaveBeenCalledTimes(2);
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'declined', message: 'Your card was declined.' } });
  });

  it('the new card fields missing from this app end as not available, before any press only', async () => {
    t.session.vaultUnavailable();
    expect(t.snap().phase).toEqual({
      name: 'closed',
      result: { status: 'failed', error: { code: 'not_available', message: expect.stringContaining('This app needs an update') } },
    });
    // After a press Vezmo hasn't decided, the sheet stays: closing it then says processing.
    const u = setup();
    await u.session.load();
    u.api.status.mockResolvedValue({ state: 'open', paymentId: 'pay_1', transactionId: null, livemode: false });
    u.api.payVault.mockRejectedValue(new VezmoApiError('network', 'Check your connection and try again.', null));
    await u.session.payVault(entry());
    u.session.vaultUnavailable();
    expect(u.snap().phase.name).toBe('ready');
  });

  it('an answer that never came but paid is the receipt', async () => {
    t.api.payVault.mockRejectedValue(new VezmoApiError('unknown', 'Something went wrong. Please try again.', 502));
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('only already_paid is paid', async () => {
    t.api.payVault.mockRejectedValue(
      new VezmoApiError('unknown', 'This payment is already being processed. Please wait a moment.', 409, 'payment_in_progress'),
    );
    await t.session.payVault(entry());
    // Asked again a few times, then said as it is; never "already paid".
    expect(t.api.payVault).toHaveBeenCalledTimes(5);
    expect(t.snap().phase).toEqual({
      name: 'ready',
      error: { code: 'unknown', message: 'This payment is already being processed. Please wait a moment.' },
    });
    t.api.payVault.mockRejectedValue(new VezmoApiError('already_paid', 'This payment has already been made.', 409, 'already_paid'));
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({
      name: 'closed',
      result: { status: 'failed', error: { code: 'already_paid', message: 'This payment has already been made.' } },
    });
  });

  it('a checkout whose card form changed is loaded again', async () => {
    t.api.checkout.mockResolvedValue({ ...vaultConfig, cardEngine: 'legacy', cardFields: null, publishableKey: 'pk_test_x' });
    t.api.payVault.mockRejectedValue(new VezmoApiError('unknown', 'Reload this page and try again.', 409, 'card_engine_changed'));
    await t.session.payVault(entry());
    expect(t.api.checkout).toHaveBeenCalledTimes(2);
    expect(t.snap().config?.cardEngine).toBe('legacy');
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: NOT_COMPLETED } });
  });

  it("the bank's page, then Vezmo asked", async () => {
    t.api.payVault.mockResolvedValue(bankStep());
    await t.session.payVault(entry());
    expect(t.bank.opened).toEqual([['https://bank.example/3ds?sig=1', false]]);
    expect(t.api.confirmVault).toHaveBeenCalledWith('tok', 'rp_1', false);
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('at most three bank steps', async () => {
    t.api.payVault.mockResolvedValue(bankStep('https://bank.example/1'));
    t.api.confirmVault
      .mockResolvedValueOnce(bankStep('https://bank.example/2'))
      .mockResolvedValueOnce(bankStep('https://bank.example/3'))
      .mockResolvedValue(bankStep('https://bank.example/4'));
    await t.session.payVault(entry());
    expect(t.bank.opened.map((o) => o[1])).toEqual([false, true, true]);
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'declined', message: BANK_STEP_AGAIN } });
  });

  it("closing the bank's page while it waits charges nothing", async () => {
    t.bank.outcomes.push('closed');
    t.api.payVault.mockResolvedValue(bankStep());
    t.api.confirmVault.mockResolvedValue(bankStep('https://bank.example/3ds?sig=2'));
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: BANK_STEP_CLOSED } });
    // Pay again: the same payment (still open at Vezmo) and its bank page again, never a new payment.
    t.api.confirmVault.mockResolvedValue(PAID);
    await t.session.payVault(entry());
    expect(t.snap().phase.name).toBe('done');
    const [first, second] = t.api.payVault.mock.calls.map((c: any[]) => c[1]);
    expect(second.clientRequestId).toBe(first.clientRequestId);
    expect(second.card).toEqual(first.card);
    expect(t.bank.opened).toHaveLength(2);
  });

  it('a decline seen only on the session makes the next press a new payment', async () => {
    t.api.payVault.mockResolvedValueOnce({ state: 'processing', routedPaymentId: 'rp_1' });
    t.api.status.mockResolvedValueOnce({ state: 'failed', paymentId: 'pay_1', transactionId: null, livemode: false });
    await t.session.payVault(entry());
    expect(t.snap().phase.name).toBe('ready');
    await t.session.payVault(entry());
    const ids = t.api.payVault.mock.calls.map((c: any[]) => c[1].clientRequestId);
    expect(ids[1]).not.toBe(ids[0]);
  });

  it("Vezmo deciding while the bank's page is open closes it", async () => {
    t.bank.waits = true;
    t.session.timing = { ...t.session.timing, askGapsMs: [0], askCapMs: 0 };
    t.api.payVault.mockResolvedValue(bankStep());
    // Still on the same page (signed anew), then paid.
    t.api.confirmVault.mockResolvedValueOnce(bankStep('https://bank.example/3ds?sig=2'));
    await t.session.payVault(entry());
    expect(t.bank.closes).toBe(1);
    expect(t.api.confirmVault).toHaveBeenCalledTimes(2);
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it("the vault's 3D Secure session is not taken yet", async () => {
    t.api.payVault.mockResolvedValue({ state: 'requires_action', routedPaymentId: 'rp_1', nextAction: { type: 'authenticate', authenticationSessionId: 'tds_1' } });
    await t.session.payVault(entry());
    expect(t.bank.opened).toEqual([]);
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: NOT_COMPLETED } });
  });

  it('a payment still being decided is read from the session', async () => {
    t.api.payVault.mockResolvedValue({ state: 'processing', routedPaymentId: 'rp_1' });
    t.api.status.mockResolvedValue({ state: 'processing', paymentId: 'pay_1', transactionId: null, livemode: false });
    await t.session.payVault(entry());
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'processing', paymentId: 'pay_1' } });
  });

  it("a card that can't be encrypted is never sent", async () => {
    t.encrypter.mockRejectedValueOnce(new Error('keys'));
    await t.session.payVault(entry());
    expect(t.api.payVault).not.toHaveBeenCalled();
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: NOT_COMPLETED } });
  });

  it('a free trial starts on the new card fields', async () => {
    const view = {
      subscriptionRef: 'SUB-1',
      status: 'INCOMPLETE',
      mode: 'setup',
      publishableKey: null,
      connectedAccountId: null,
      amount: 0,
      recurringAmount: 9.99,
      currency: 'USD',
      planName: 'Pro',
      interval: 'MONTH',
      intervalCount: 1,
      trialDays: 14,
      merchant: { name: 'FRUVANTA', logo: null, color: null },
      customer: { email: 'avery@example.com', name: 'Avery Example' },
      consentText: 'You agree.',
      localOffer: null,
      livemode: false,
      nextChargeAt: null,
      manageUrl: null,
      cardEngine: 'vault',
      cardFields: { teamId: 'team_sandbox', appId: 'app_sandbox_test' },
    } as SubscriptionView;
    expect(configFromSubscription(view).cardEngine).toBe('vault');
    const u = setup(vaultConfig, 'subscription');
    u.api.subscription.mockResolvedValue(view);
    u.api.payVault.mockResolvedValue({ state: 'succeeded', routedPaymentId: 'rp_1', paymentId: null, transactionId: null, payment: { status: 'trialing', subscriptionRef: 'SUB-1' } });
    await u.session.load();
    await u.session.payVault(entry());
    expect(u.api.payVault.mock.calls[0]![2]).toBe(true);
    expect(u.snap().phase).toEqual({
      name: 'done',
      result: { status: 'succeeded', paymentId: null, transactionId: null, subscription: { ref: 'SUB-1', status: 'trialing' } },
    });
  });
});

describe('the dev stand-in for the card vault (the web’s fakeCardEngineOn)', () => {
  const devFields = { ...vaultConfig, cardFields: FAKE_IDS };

  it('sends a shared test card as its token on a dev host, never through the vault’s SDK', async () => {
    const t = setup(devFields, 'payment', 'api.dev.vezmo.com');
    await t.session.load();
    await t.session.payVault(entry());
    expect((t.api.payVault.mock.calls[0] as any[])[1].card).toEqual({ number: 'ev:test:visa_ok', cvc: 'ev:test:cvc', expMonth: 12, expYear: 2030 });
    expect(t.encrypter).not.toHaveBeenCalled();
    expect(t.snap().phase).toEqual({ name: 'done', result: { status: 'succeeded', paymentId: 'pay_1', transactionId: 'VT1' } });
  });

  it('refuses any other card and sends nothing', async () => {
    const t = setup(devFields, 'payment', 'api.dev.vezmo.com');
    await t.session.load();
    await t.session.payVault(new VaultEntry('4111111111111111', 12, 2030, '123', {}));
    expect(t.api.payVault).not.toHaveBeenCalled();
    expect(t.encrypter).not.toHaveBeenCalled();
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: NOT_COMPLETED } });
  });

  it.each(['api.vezmo.com', 'dev.vezmo.com.example.com', null])('the dev fields on %s are refused, nothing sent', async (host) => {
    const t = setup(devFields, 'payment', host);
    await t.session.load();
    await t.session.payVault(entry());
    expect(t.api.payVault).not.toHaveBeenCalled();
    expect(t.encrypter).not.toHaveBeenCalled();
    expect(t.snap().phase).toEqual({ name: 'ready', error: { code: 'unknown', message: NOT_COMPLETED } });
  });

  it('a real vault app is encrypted by the vault’s SDK even on a dev host', async () => {
    const t = setup(vaultConfig, 'payment', 'api.dev.vezmo.com');
    await t.session.load();
    await t.session.payVault(entry());
    expect(t.encrypter).toHaveBeenCalledTimes(2);
    expect((t.api.payVault.mock.calls[0] as any[])[1].card.number).toBe('ev:test:1');
  });

  it("dev hosts are Vezmo's dev ones and the machine's own", () => {
    for (const h of ['api.dev.vezmo.com', 'API.DEV.VEZMO.COM', 'localhost', '127.0.0.1', '10.0.2.2']) expect(isDevHost(h)).toBe(true);
    for (const h of ['api.vezmo.com', 'dev.vezmo.com', 'api.dev.vezmo.com.example.com', 'devvezmo.com', '', null]) expect(isDevHost(h)).toBe(false);
    expect(hostOf('https://api.dev.vezmo.com/api/v1')).toBe('api.dev.vezmo.com');
    expect(hostOf('http://10.0.2.2:3000/api/v1')).toBe('10.0.2.2');
    expect(hostOf('not a url')).toBeNull();
  });
});
