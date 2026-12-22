// The test alarm ("Ring in 1 minute"): the user hears the real alarm once,
// while awake, and turns it off with one tap.
import { useEffect, useState } from 'react';
import { BackHandler, Pressable, StyleSheet, Text, View } from 'react-native';
import { StatusBar } from 'expo-status-bar';
import { playAlarmSound, showOverLockScreen } from '../../services/alarm';
import { brand, fonts } from '../../theme';
import { splitClock } from '../../utils/dates';

interface Props {
  onTurnOff: () => void;
}

export function TestRingScreen({ onTurnOff }: Props) {
  const [now] = useState(new Date());

  useEffect(() => {
    playAlarmSound();
    showOverLockScreen(true);
    const back = BackHandler.addEventListener('hardwareBackPress', () => true);
    return () => back.remove();
  }, []);

  const { time, suffix } = splitClock(now);

  return (
    <View style={styles.container}>
      <StatusBar style="light" />
      <Text style={styles.time}>
        {time}
        {suffix ? <Text style={styles.suffix}> {suffix}</Text> : null}
      </Text>
      <View style={styles.card}>
        <Text style={styles.label}>Test alarm</Text>
        <Text style={styles.title}>Your alarm works</Text>
        <Text style={styles.body}>
          This is how KindRise wakes you. It starts quiet and gets louder, and turns the volume up to full if you do not
          touch it.
        </Text>
        <Pressable onPress={onTurnOff} style={styles.btn} accessibilityRole="button">
          <Text style={styles.btnText}>Turn it off</Text>
        </Pressable>
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  container: { flex: 1, backgroundColor: brand.night, paddingTop: 72, paddingHorizontal: 24 },
  time: { fontFamily: fonts.display, fontSize: 72, color: brand.white, textAlign: 'center' },
  suffix: { fontFamily: fonts.read, fontSize: 20, color: brand.mist },
  card: { backgroundColor: brand.linen, borderRadius: 24, padding: 22, marginTop: 48 },
  label: { fontFamily: fonts.readBold, fontSize: 12, letterSpacing: 1, color: brand.stone },
  title: { fontFamily: fonts.display, fontSize: 28, color: brand.ink, marginTop: 6 },
  body: { fontFamily: fonts.read, fontSize: 16, color: brand.stone, marginTop: 4 },
  btn: { backgroundColor: brand.amber, borderRadius: 16, minHeight: 58, alignItems: 'center', justifyContent: 'center', marginTop: 18 },
  btnText: { fontFamily: fonts.readBold, fontSize: 18, color: brand.ink },
});
