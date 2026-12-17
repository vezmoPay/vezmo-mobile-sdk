import { afterEach, describe, expect, it, jest } from '@jest/globals';
import { Modal, Platform, StatusBar } from 'react-native';
import { act, create, type ReactTestRenderer } from 'react-test-renderer';
import { paletteFor } from '../theme';
import { BankStepModal } from '../VaultForm';

// The bank's page itself is a web view: not what is tested here (the bar above it is).
jest.mock('react-native-webview', () => ({ WebView: () => null }));
jest.mock('@evervault/react-native', () => ({ EvervaultProvider: ({ children }: any) => children, useEvervault: () => ({}) }));

/** G10 e2e: on Android the bank page's bar sat under the status bar (the clock over its title, the icons over Close). */
describe("the bank page's bar", () => {
  let restore: { restore(): void } | null = null;
  afterEach(() => restore?.restore());

  it('starts below the status bar on Android', async () => {
    restore = jest.replaceProperty(Platform, 'OS', 'android');
    const height = StatusBar.currentHeight ?? 24;
    let root!: ReactTestRenderer;
    await act(async () => {
      root = create(<BankStepModal url="https://bank.example/3ds" again={false} p={paletteFor('light')} s={{} as any} onEnd={() => undefined} />);
    });
    const modal = root.root.findByType(Modal);
    expect(modal.props.statusBarTranslucent).toBe(true);
    // The modal's first view carries the inset.
    const top = modal.findAll((n) => typeof n.type !== 'string' && n.props.style?.paddingTop !== undefined)[0];
    expect(top?.props.style.paddingTop).toBe(height);
    expect(height).toBeGreaterThan(0);
    await act(async () => root.unmount());
  });
});
