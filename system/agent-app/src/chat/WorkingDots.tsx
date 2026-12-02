import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import {chatColors, themedStyles} from './chatTheme';
import {CYCLE_MS, REST_OPACITY, thinkingPose} from './dotMatrix';
import {useMotionAllowed} from './useMotionAllowed';

const CENTRES = [2, 8, 14];
// The designer pose sampled across one cycle; the native driver interpolates between samples,
// so the loop runs off the JS thread instead of re-rendering React on every frame.
const SAMPLES = 50;
const INPUT = Array.from({length: SAMPLES + 1}, (_, i) => i / SAMPLES);
const POSES = INPUT.map(at => thinkingPose(at * CYCLE_MS));
const TRACKS = REST_OPACITY.map((_, dot) => ({opacity: POSES.map(pose => pose.opacity[dot]), scale: POSES.map(pose => pose.scale[dot])}));

/** The 16 dp nine-dot loader from the app-building capsule, in the chat's text colour. */
export function WorkingDots({size = 16}: {size?: number}) {
  const moving = useMotionAllowed();
  const [phase] = useState(() => new Animated.Value(0));
  useEffect(() => {
    phase.setValue(0);
    if (!moving) return;
    const loop = Animated.loop(Animated.timing(phase, {toValue: 1, duration: CYCLE_MS, easing: Easing.linear, useNativeDriver: true, isInteraction: false}));
    loop.start();
    return () => loop.stop();
  }, [phase, moving]);
  const unit = size / 16, radius = 2 * unit;
  return <View pointerEvents="none" style={{width: size, height: size}}>
    {CENTRES.flatMap((cy, row) => CENTRES.map((cx, col) => {
      const index = row * 3 + col;
      // Reduced motion shows the resting pattern.
      const opacity = moving ? phase.interpolate({inputRange: INPUT, outputRange: TRACKS[index].opacity}) : REST_OPACITY[index];
      const scale = moving ? phase.interpolate({inputRange: INPUT, outputRange: TRACKS[index].scale}) : 1;
      return <Animated.View key={index} style={[styles.dot, {
        left: cx * unit - radius, top: cy * unit - radius, width: radius * 2, height: radius * 2, borderRadius: radius,
        opacity, transform: [{scale}],
      }]}/>;
    }))}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  dot: {position: 'absolute', backgroundColor: chatColors.textPrimary},
}));
