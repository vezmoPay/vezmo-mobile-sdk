import { describe, expect, it, jest } from '@jest/globals';
import { lazy, Suspense } from 'react';
import { Text } from 'react-native';
import { act, create, type ReactTestRenderer } from 'react-test-renderer';
import { Contained } from '../CheckoutSheet';

describe('the new card fields failing in an app without their native parts', () => {
  it('stays inside the sheet: the app keeps its screen, the sheet is told', async () => {
    // As the card vault's provider does when its native module isn't linked.
    const Unlinked = lazy(async () => ({
      default: (): null => {
        throw new Error('NativeEvervault is not available.');
      },
    }));
    const onError = jest.fn();
    const quiet = jest.spyOn(console, 'error').mockImplementation(() => undefined);
    let root!: ReactTestRenderer;
    await act(async () => {
      root = create(
        <>
          <Text>merchant screen</Text>
          <Contained onError={onError}>
            <Suspense fallback={null}>
              <Unlinked />
            </Suspense>
          </Contained>
        </>,
      );
    });
    quiet.mockRestore();
    expect(onError).toHaveBeenCalledTimes(1);
    expect(root.root.findByType(Text).props.children).toBe('merchant screen');
  });
});
