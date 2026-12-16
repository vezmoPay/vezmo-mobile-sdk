import { forwardRef, useEffect, useImperativeHandle, useMemo, useState } from 'react';
import { FlatList, Modal, Platform, Pressable, StyleSheet, TextInput, View } from 'react-native';
import { EvervaultProvider, useEvervault } from '@evervault/react-native';
import { WebView } from 'react-native-webview';
import type { CheckoutSession } from './CheckoutSession';
import type { SheetPalette } from './theme';
import type { CheckoutConfig } from './types';
import { Banner, BrandTile, Cross, MAX_TEXT_SCALE, Text, type Styles } from './ui';
import {
  cardBrand,
  cardProblem,
  digitsOf,
  expiryOf,
  formatExpiry,
  formatNumber,
  isBankStepReturn,
  VaultEntry,
  type BankStepOutcome,
} from './vault';

export interface VaultFormHandle {
  /** Check the card and who pays, then pay (the sheet's pinned button calls this). */
  submit(): void;
}

interface VaultFormProps {
  session: CheckoutSession;
  config: CheckoutConfig & { cardFields: { teamId: string; appId: string } };
  busy: boolean;
  /** The last try failed. */
  error: string | null;
  p: SheetPalette;
  s: Styles;
  onPay(entry: VaultEntry): void;
}

/**
 * The new card fields in the sheet: number, expiry and security code in one field group (as the web checkout), then what
 * the session lacks of who pays. The card vault's own SDK encrypts the number and security code at Pay.
 */
export const VaultForm = forwardRef<VaultFormHandle, VaultFormProps>(function VaultForm(props, ref) {
  const { teamId, appId } = props.config.cardFields;
  return (
    <EvervaultProvider teamId={teamId} appId={appId}>
      <Fields {...props} ref={ref} />
    </EvervaultProvider>
  );
});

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

const Fields = forwardRef<VaultFormHandle, VaultFormProps>(function Fields(props, ref) {
  const { session, config, s, p } = props;
  const { encrypt } = useEvervault();
  useEffect(() => {
    session.attachEncrypter(async (value) => String(await encrypt(value)));
    return () => session.attachEncrypter(null);
  }, [session, encrypt]);

  const asks = useMemo(() => vaultAsks(config), [config]);
  const [number, setNumber] = useState('');
  const [expiry, setExpiry] = useState('');
  const [cvc, setCvc] = useState('');
  const [name, setName] = useState('');
  const [email, setEmail] = useState('');
  const [country, setCountry] = useState(
    () => config.customerAddress?.country?.trim().toUpperCase() || deviceRegion() || 'US',
  );
  const [postalCode, setPostalCode] = useState(config.customerAddress?.postalCode?.trim() ?? '');
  const [tried, setTried] = useState(false);
  const [picking, setPicking] = useState(false);

  const problem =
    cardProblem(number, expiry, cvc) ??
    (asks.name && !name.trim()
      ? 'Enter your name.'
      : asks.email && !email.includes('@')
        ? 'Enter your email to pay.'
        : asks.address && (country.length !== 2 || !postalCode.trim())
          ? 'Enter the card, the name on it, your country and postal code.'
          : null);

  // Any change: the next press of Pay is a new payment.
  const edit = (set: (v: string) => void) => (v: string) => {
    set(v);
    session.vaultEdited();
  };

  useImperativeHandle(ref, () => ({
    submit() {
      setTried(true);
      const e = expiryOf(expiry);
      if (problem || !e) return;
      props.onPay(
        new VaultEntry(digitsOf(number), e.month, e.year, digitsOf(cvc), {
          ...(asks.name ? { name: name.trim() } : {}),
          ...(asks.email ? { email: email.trim() } : {}),
          ...(asks.address ? { postalCode: postalCode.trim(), country } : {}),
        }),
      );
    },
  }));

  const mark = cardBrand(digitsOf(number));
  const cardInput = (label: string, placeholder: string, value: string, set: (v: string) => void, extra: object = {}) => (
    <TextInput
      value={value}
      onChangeText={edit(set)}
      placeholder={placeholder}
      placeholderTextColor={p.onDisabled}
      keyboardType="number-pad"
      autoCorrect={false}
      editable={!props.busy}
      maxFontSizeMultiplier={MAX_TEXT_SCALE}
      accessibilityLabel={label}
      style={[s.input, local.cardInput]}
      {...extra}
    />
  );
  const field = (label: string, value: string, set: (v: string) => void, extra: object = {}) => (
    <View style={{ gap: 6, flex: 1 }}>
      <Text style={s.label}>{label}</Text>
      <TextInput
        value={value}
        onChangeText={edit(set)}
        style={s.input}
        placeholderTextColor={p.onDisabled}
        autoCorrect={false}
        editable={!props.busy}
        maxFontSizeMultiplier={MAX_TEXT_SCALE}
        accessibilityLabel={label}
        {...extra}
      />
    </View>
  );

  const shown = (tried && problem) || props.error;
  return (
    <View style={{ gap: 14 }}>
      <View style={s.section}>
        <View style={s.labelRow}>
          <Text style={s.label}>Card</Text>
          <View style={s.marks} accessible accessibilityLabel="Visa, Mastercard, American Express and Discover accepted">
            <BrandTile mark="visa" s={s} />
            <BrandTile mark="mastercard" s={s} />
            <BrandTile mark="amex" s={s} />
            <BrandTile mark="discover" s={s} />
          </View>
        </View>
        <View style={[s.group, { paddingHorizontal: 0 }]}>
          <View style={local.row}>
            {cardInput('Card number', '1234 1234 1234 1234', number, (v) => setNumber(formatNumber(v)), {
              autoComplete: 'cc-number',
              textContentType: 'creditCardNumber',
              testID: 'vezmo-card-number',
              style: [s.input, local.cardInput, { flex: 1 }],
            })}
            {mark !== 'other' && <BrandTile mark={mark} s={s} />}
          </View>
          <View style={[local.row, { borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: p.fieldLine }]}>
            {cardInput('Expiry date', 'MM / YY', expiry, (v) => setExpiry(formatExpiry(v)), {
              autoComplete: 'cc-exp',
              testID: 'vezmo-card-expiry',
              style: [s.input, local.cardInput, { flex: 1 }],
            })}
            <View style={{ width: StyleSheet.hairlineWidth, alignSelf: 'stretch', backgroundColor: p.fieldLine }} />
            {cardInput('Security code', 'CVC', cvc, (v) => setCvc(digitsOf(v).slice(0, 4)), {
              autoComplete: 'cc-csc',
              testID: 'vezmo-card-cvc',
              style: [s.input, local.cardInput, { flex: 1, paddingLeft: 14 }],
            })}
          </View>
        </View>
      </View>
      {(asks.name || asks.email || asks.address) && (
        <View style={{ gap: 14 }}>
          <Text style={s.label}>Billing details</Text>
          {asks.name &&
            field('Full name', name, setName, { autoComplete: 'name', textContentType: 'name', placeholder: 'First and last name' })}
          {asks.email &&
            field('Email', email, setEmail, {
              autoComplete: 'email',
              textContentType: 'emailAddress',
              keyboardType: 'email-address',
              autoCapitalize: 'none',
              placeholder: 'you@example.com',
            })}
          {asks.address && (
            <View style={{ flexDirection: 'row', gap: 10 }}>
              <View style={{ gap: 6, flex: 1 }}>
                <Text style={s.label}>Country</Text>
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={`Country, ${countryName(country)}`}
                  disabled={props.busy}
                  onPress={() => setPicking(true)}
                  style={[s.input, { justifyContent: 'center' }]}
                >
                  <Text style={{ color: p.ink, fontSize: 16 }} numberOfLines={1}>
                    {countryName(country)}
                  </Text>
                </Pressable>
              </View>
              {field('Postal code', postalCode, setPostalCode, { autoComplete: 'postal-code', textContentType: 'postalCode', placeholder: 'Postal code' })}
            </View>
          )}
        </View>
      )}
      {!!shown && <Banner text={shown} s={s} p={p} />}
      <Modal visible={picking} animationType="slide" transparent onRequestClose={() => setPicking(false)}>
        <View style={[local.picker, { backgroundColor: p.surface }]}>
          <FlatList
            data={COUNTRIES}
            keyExtractor={(c) => c}
            renderItem={({ item }) => (
              <Pressable
                accessibilityRole="button"
                onPress={() => {
                  edit(setCountry)(item);
                  setPicking(false);
                }}
                style={local.pickerRow}
              >
                <Text style={{ color: item === country ? p.accent : p.ink, fontSize: 15 }}>{countryName(item)}</Text>
              </Pressable>
            )}
          />
        </View>
      </Modal>
    </View>
  );
});

/**
 * The bank's page, full screen over the sheet: our bar (what it is, and Close), the page below. Ends on Vezmo's return
 * page or Close.
 */
export function BankStepModal(props: { url: string; again: boolean; p: SheetPalette; s: Styles; onEnd(outcome: BankStepOutcome): void }) {
  const { p, s } = props;
  const back = (url?: string | null) => {
    if (!isBankStepReturn(url)) return false;
    props.onEnd('done');
    return true;
  };
  return (
    <Modal visible animationType="slide" presentationStyle="fullScreen" onRequestClose={() => props.onEnd('closed')}>
      <View style={{ flex: 1, backgroundColor: p.surface, paddingTop: TOP_INSET }}>
        <View style={[local.bar, { borderBottomColor: p.line }]}>
          <View style={{ flex: 1, gap: 2 }}>
            <Text accessibilityRole="header" style={{ color: p.ink, fontSize: 17, fontWeight: '600' }}>
              Confirm with your bank
            </Text>
            <Text style={s.hint}>
              {props.again
                ? 'Your bank asked to confirm this payment once more.'
                : 'Your bank wants to confirm this payment. Follow the steps below.'}
            </Text>
          </View>
          <Pressable
            testID="vezmo-bank-step-close"
            accessibilityRole="button"
            accessibilityLabel="Close"
            onPress={() => props.onEnd('closed')}
            hitSlop={12}
            style={[local.close, { backgroundColor: p.fill }]}
          >
            <Cross color={p.ink2} size={11} />
          </Pressable>
        </View>
        <WebView
          testID="vezmo-bank-step"
          source={{ uri: props.url }}
          incognito
          setSupportMultipleWindows={false}
          onShouldStartLoadWithRequest={(req) => !back(req.url)}
          onNavigationStateChange={(nav) => void back(nav.url)}
          style={{ flex: 1 }}
        />
      </View>
    </Modal>
  );
}

// ponytail: fixed top inset as the sheet's fixed bottom one; read the real one if a merchant app needs it to the point.
const TOP_INSET = Platform.OS === 'ios' ? 54 : 0;

function deviceRegion(): string | null {
  try {
    const locale = Intl.DateTimeFormat().resolvedOptions().locale;
    const region = /[-_]([A-Z]{2})\b/.exec(locale)?.[1];
    return region ?? null;
  } catch {
    return null;
  }
}

/** The country's name in the phone's language where it can say, else its code. */
function countryName(code: string): string {
  try {
    const Names = (Intl as unknown as { DisplayNames?: new (l: string[], o: { type: string }) => { of(c: string): string | undefined } })
      .DisplayNames;
    return (Names && new Names([], { type: 'region' }).of(code)) || code;
  } catch {
    return code;
  }
}

/** ISO 3166-1 alpha-2. */
const COUNTRIES = (
  'AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT BV BW BY BZ CA ' +
  'CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH ER ES ET FI FJ FK FM FO FR GA GB ' +
  'GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT HU ID IE IL IM IN IO IQ IR IS IT JE JM JO JP KE KG ' +
  'KH KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV ' +
  'MW MX MY MZ NA NC NE NF NG NI NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW SA SB ' +
  'SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ UA UG UM US ' +
  'UY UZ VA VC VE VG VI VN VU WF WS YE YT ZA ZM ZW'
).split(' ');

const local = StyleSheet.create({
  row: { flexDirection: 'row', alignItems: 'center', paddingRight: 14 },
  cardInput: { borderWidth: 0, backgroundColor: 'transparent', borderRadius: 0 },
  bar: { flexDirection: 'row', alignItems: 'flex-start', gap: 12, paddingHorizontal: 20, paddingVertical: 12, borderBottomWidth: StyleSheet.hairlineWidth },
  close: { width: 30, height: 30, borderRadius: 15, alignItems: 'center', justifyContent: 'center' },
  picker: { marginTop: 120, flex: 1, borderTopLeftRadius: 20, borderTopRightRadius: 20, paddingVertical: 8 },
  pickerRow: { paddingHorizontal: 20, paddingVertical: 12 },
});
