import { afterEach, beforeEach, describe, expect, it, jest } from '@jest/globals';
import { KeyboardAvoidingView, Platform } from 'react-native';
import { act, create, type ReactTestRenderer } from 'react-test-renderer';
import { CheckoutSession } from '../CheckoutSession';
import { CheckoutSheet } from '../CheckoutSheet';

/** G10 e2e: on Android the keyboard covered the card fields (the buyer couldn't see what they typed). */
describe('the sheet and the keyboard', () => {
  // The sheet's loading shimmer runs on timers: faked, so nothing is left running after the test.
  beforeEach(() => {
    jest.useFakeTimers();
  });
  afterEach(() => {
    jest.useRealTimers();
  });

  it.each(['android', 'ios'] as const)('rises above the keyboard on %s', async (os) => {
    const restore = jest.replaceProperty(Platform, 'OS', os);
    const session = new CheckoutSession({} as any, 'tok', null);
    let root!: ReactTestRenderer;
    await act(async () => {
      root = create(<CheckoutSheet session={session} merchantDisplayName={undefined} returnUrl={null} onClose={() => undefined} />);
    });
    expect(root.root.findByType(KeyboardAvoidingView).props.behavior).toBe('padding');
    await act(async () => root.unmount());
    restore.restore();
  });
});
