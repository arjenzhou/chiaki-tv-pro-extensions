#!/usr/bin/env bash
set -euo pipefail
# Host replays run production StreamInput against deterministic Android event adapters.
# Run from the repository root. No controller, ADB, console or app installation is needed.
jdk=${AUDIT_JDK:?Set AUDIT_JDK to the JDK directory}
sdk=${AUDIT_ANDROID_JAR:?Set AUDIT_ANDROID_JAR to the Android 35 stub jar}
cache=${AUDIT_GRADLE_MODULES:?Set AUDIT_GRADLE_MODULES to Gradle modules-2/files-2.1}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
pick() { find "$cache" -name "$1" -print -quit; }
kotlin=$(pick 'kotlin-stdlib-2.0.21.jar')
coroutines=$(pick 'kotlinx-coroutines-core-jvm-1.9.0.jar')
if [[ -z "$coroutines" ]]; then coroutines=$(pick 'kotlinx-coroutines-core-jvm-1.8.1.jar'); fi
annotations=$(pick 'annotations-13.0.jar')
compiler="$(pick 'kotlin-compiler-embeddable-2.0.21.jar'):$kotlin:$(pick 'kotlin-script-runtime-2.0.21.jar'):$(pick 'kotlin-reflect-*.jar'):$(pick 'kotlin-daemon-embeddable-2.0.21.jar'):$(pick 'trove4j-*.jar'):$coroutines:$annotations"
junit="$(pick junit-4.13.2.jar):$(pick 'hamcrest-core-1.3.jar')"
cp="$kotlin:$coroutines:$junit:$annotations"
base=app/src/main/java/com/chiaking/tv
test=app/src/test/java/com/chiaking/tv
src="$base/session"
extensions=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
suite="$extensions/tools/integration/src/test/java/com/chiaking/tv"
pad="$extensions/controllers/dualsense/src"
devices=java/com/chiaking/tv/platform/extensions
pad_code="$pad/main/$devices/controller/dualsense"
"$jdk/bin/javac" --release 8 -d "$tmp/shared" \
    "$base/platform/transport"/{PadDriver,RadioSpec,FrameHex}.java "$base/platform/compat/PadDrivers.java" \
    "$pad_code"/*.java
cp="$tmp/shared:$cp:app/src/main/resources"
resources="$tmp/shared/chiaki-device-packs"
mkdir -p "$resources" "$tmp/shared/META-INF/services"
cp "$extensions"/{tools/preinstalled.sha256,catalog.v2} "$resources/"
(cd "$extensions" && cp --parents */*/*/profile.ctp "$resources/")
python3 -c '
import pathlib, sys
root = pathlib.Path(sys.argv[1])
names = sorted({p.read_text("ascii").strip() for p in root.glob("*/*/src/main/provider") if p.parents[3].name in {"controllers", "hosts", "peripherals"}})
pathlib.Path(sys.argv[2]).write_text("\n".join(names) + "\n", "ascii")
' "$extensions" "$tmp/shared/META-INF/services/com.chiaking.tv.platform.packs.DeviceProvider"
bridge=app/src/main/java/com/metallic/chiaki/lib/Chiaki.kt
{ printf 'package com.metallic.chiaki.lib\nimport kotlin.math.abs\n'; sed -n '/^private fun maxAbs/,/^class QuitReason/{ /^class QuitReason/d; p; }' "$bridge"; } > "$tmp/ControllerState.kt"
{ printf 'package com.chiaking.tv.session\nimport android.view.MotionEvent\n'; sed -n '/^internal fun physicalTouchpadClick/,/^internal enum class PadCapture/p' "$src/PadPointer.kt"; } > "$tmp/PadPointer.kt"
{ printf 'package com.chiaking.tv.session\n'; sed -n '/^internal data class PadRumble/,$p' "$src/ControllerFeedback.kt"; } > "$tmp/FeedbackPrimitives.kt"
"$jdk/bin/javap" -classpath "$sdk" -constants android.view.KeyEvent android.view.MotionEvent android.view.InputDevice > "$tmp/android.txt"
python3 - "$tmp" "$src" "$extensions" <<'PY'
from pathlib import Path
import re, sys
d, src, extensions = map(Path, sys.argv[1:])
text = 'package android.view\n'
fields = {
    'KeyEvent': '''val downTime:Long = 0, val eventTime:Long = 0, val action:Int = ACTION_DOWN, val keyCode:Int = 0, val repeatCount:Int = 0, val metaState:Int = 0, val deviceId:Int = 1, val scanCode:Int = 0, val flags:Int = 0, val source:Int = InputDevice.SOURCE_GAMEPAD, val pad:InputDevice? = null''',
    'MotionEvent': '''val axes:Map<Int,Float> = emptyMap(), val source:Int = InputDevice.SOURCE_JOYSTICK, val deviceId:Int = 1, val actionMasked:Int = ACTION_MOVE, val actionButton:Int = 0, val buttonState:Int = 0, val points:List<Pair<Float,Float>> = emptyList(), val actionIndex:Int = 0, val ranges:Map<Int, Pair<Float, Float>> = emptyMap(), val history:List<Map<Int,Float>> = emptyList(), val firstAt:Long = android.os.SystemClock.uptimeMillis()''',
    'InputDevice': '''val id:Int = 1, val vendorId:Int = ReplayPad.vendor, val productId:Int = ReplayPad.product, val name:String = ReplayPad.name, val sources:Int = SOURCE_GAMEPAD, val isVirtual:Boolean = false, val descriptor:String = "pad-$id", val ranges:Map<Int, Pair<Float, Float>> = emptyMap(), val gameKeys:Int = 6'''
}
methods = {
    'KeyEvent': '''val device get() = pad ?: InputDevice(deviceId)''',
    'MotionEvent': '''val device get() = InputDevice(deviceId, sources=InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, ranges = ranges)
      val historySize get() = history.size
      fun getHistoricalEventTime(i:Int) = firstAt+i
      fun getHistoricalAxisValue(axis:Int, i:Int) = history[i][axis] ?: 0f
      val pointerCount get() = points.size
      fun isFromSource(source:Int) = this.source and source == source
      fun getAxisValue(axis:Int) = axes[axis] ?: 0f
      fun getX(index:Int) = points[index].first
      fun getY(index:Int) = points[index].second
      fun getPointerId(index:Int) = index''',
    'InputDevice': '''data class MotionRange(val min:Float = 0f, val range:Float = 100f, val source:Int = SOURCE_TOUCHPAD, val axis:Int = 0, val flat:Float = 0f) { val max get() = min + range }
      val motionRanges = emptyList<MotionRange>()
      fun supportsSource(source:Int) = sources and source == source
      fun hasKeys(vararg keys:Int): BooleanArray = when (gameKeys) {
          -2 -> throw SecurityException("unavailable")
          -1 -> BooleanArray(0)
          else -> BooleanArray(keys.size) { it < gameKeys }
      }
      fun getMotionRange(axis:Int, source:Int): MotionRange? = if(source == SOURCE_TOUCHPAD)
          MotionRange(axis=axis,source=source) else ranges[axis]?.let { MotionRange(it.first,it.second-it.first,source,axis) }'''
}
android=(d/'android.txt').read_text()
for name, constructor in fields.items():
    block = android.split(' class android.view.' + name, 1)[1].split('\n}', 1)[0]
    text += 'class ' + name + '(' + constructor + ') {\n' + methods[name] + '\ncompanion object {\n'
    for field, value in re.findall(r'public static final int (\w+) = (-?\d+);', block):
        text += f'const val {field} = {value}\n'
    text += '}\n}\n'
(d/'AndroidView.kt').write_text(text)
sources = [src / 'PadBindings.kt', *extensions.glob('*/*/src/main/java/**/*.kt')]
names = sorted({key for path in sources for key in re.findall(r'R\.string\.(\w+)', path.read_text())})
(d/'Resources.kt').write_text('package com.chiaking.tv\nobject R { object string {\n'+''.join(f'const val {s} = {i}\n' for i,s in enumerate(names))+'}}\n')
PY
sed -n '/^internal fun isAbsolutePadSource/,/^internal fun physicalTouchpadClick/{ /^internal fun physicalTouchpadClick/d; p; }' "$src/PadPointer.kt" >> "$tmp/PadPointer.kt"
sed -i '/^import android.view.MotionEvent/a import android.view.InputDevice' "$tmp/PadPointer.kt"
printf 'package com.squareup.moshi\nannotation class JsonClass(val generateAdapter: Boolean)\n' > "$tmp/Moshi.kt"
printf 'package android.os\nobject Build { object VERSION { var SDK_INT = 34; val RELEASE = "14" }; val BRAND = "test"; val MODEL = "test"; val DEVICE = "test"; val BOARD = "test"; val HARDWARE = "test"; val SOC_MODEL = "unknown"; val SOC_MANUFACTURER = "test"; val ID = "test"; val SUPPORTED_ABIS: Array<String>? = arrayOf("arm64-v8a") }\n' > "$tmp/Build.kt"
printf 'package android.content\nclass Context\n' > "$tmp/Context.kt"
printf 'package androidx.lifecycle\ninterface LifecycleOwner\n' > "$tmp/Lifecycle.kt"
cat > "$tmp/Preferences.kt" <<'KOTLIN'
package com.chiaking.tv.common.settings
import com.chiaking.tv.session.PadKey
import com.chiaking.tv.session.PadTarget
class Preferences {
    var immediate = false
    internal var profiles = com.chiaking.tv.common.settings.ControllerProfiles()
    private var observer: (() -> Unit)? = null
    fun observeControllerTuning(onChanged: () -> Unit): AutoCloseable {
        observer = onChanged
        return AutoCloseable { observer = null }
    }
    internal fun controllerProfiles() = profiles
    fun notifyProfileChange() { observer?.invoke() }
    internal fun defaultControllerTuning() = ControllerTuning(mapping = padBindings, chord = customHudChord, shortcut = menuShortcut,
        windowMs = if(immediate) 0 else 120, deadZone = stickDeadZone, gyroMode = gyroStick,
        gyroSensitivity = gyroSensitivity, gyroInvertX = gyroInvertX, gyroInvertY = gyroInvertY)
    enum class MenuShortcut { L3_R3, SELECT_START, SHOULDERS, PS_TOUCHPAD }
    enum class GyroStick { OFF, ALWAYS, ADS }
    enum class TouchpadMode { NATIVE, CLICK, SHARE }
    val customHudChord = emptySet<PadKey>()
    var menuShortcut = MenuShortcut.L3_R3
    val padBindings = emptyMap<PadKey, PadTarget>()
    var dpadAsController = false
    val motionEnabled = false
    val swapCrossMoon = false
    val gyroStick = GyroStick.OFF
    val gyroSensitivity = 100
    val gyroInvertX = false
    val gyroInvertY = false
    val stickDeadZone = 5
    val swapSticks = false
    var touchpadMode = TouchpadMode.NATIVE
    val autoSprint = false
}
KOTLIN
cat > "$tmp/InputFakes.kt" <<'KOTLIN'
package com.chiaking.tv.session
import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.LifecycleOwner
import com.chiaking.tv.common.settings.Preferences
import com.metallic.chiaki.lib.ControllerState
class PadManager(context: Context, preferences: Preferences) {
    companion object { const val MAX_PADS = 7 }
    var slots = mapOf(0 to 1, 1 to 2)
    val primaryDeviceId get() = slots[0] ?: -1
    var slotsChangedCallback: ((Map<Int, Int>) -> Unit)? = null
    var deviceChangedCallback: ((Int) -> Unit)? = null
    var deviceRemovedCallback: ((Int) -> Unit)? = null
    val pads = kotlinx.coroutines.flow.MutableStateFlow(slots.values.map { InputDevice(it) })
    fun changeSlots(now: Map<Int, Int>) { slots = now; pads.value = now.values.map { InputDevice(it) }; slotsChangedCallback?.invoke(now) }
    fun isSessionGamepad(device: InputDevice?) = device?.id in slots.values
    fun isNavigationOnly(device: InputDevice?) = false
    fun isPrimary(id: Int) = primaryDeviceId == id
    fun slotOf(id: Int) = slots.entries.firstOrNull { it.value == id }?.key
    fun stop() {}
}
internal enum class MotionAvailability { OFF, PAUSED, OLD_ANDROID, NO_PAD, NO_SENSORS, FAILED, WAITING, ACTIVE }
internal data class MotionStatus(val availability: MotionAvailability)
internal enum class VibrationResult { NONE, REQUESTED, UNAVAILABLE, ERROR }
internal class StreamMotionSensors(enabled: Boolean, primary: () -> Int, changed: () -> Unit) {
    val angularRate: MotionVector? = null
    val status = kotlinx.coroutines.flow.MutableStateFlow(MotionStatus(MotionAvailability.OFF))
    fun deviceChanged(it: Int) {}
    fun dispose() {}
    fun reset() {}
    fun applySettings(tilt: Boolean?, deadband: Boolean?) {}
    fun calibrate() {}
    fun applyTo(state: ControllerState) {}
    fun observe(owner: LifecycleOwner) {}
    fun unobserve(owner: LifecycleOwner) {}
}
internal fun padPointerSlot(event: MotionEvent, pads: PadManager) = pads.slotOf(event.deviceId)
KOTLIN
cat > "$tmp/AndroidTime.kt" <<'KOTLIN'
package android.os

class Looper { companion object { fun getMainLooper() = Looper() } }
object SystemClock {
    private val pending = mutableMapOf<Runnable, Long>()
    private var now = 1000L
    fun uptimeMillis() = now
    fun post(action: Runnable, delay: Long) { pending[action] = now + delay }
    fun remove(action: Runnable) { pending.remove(action) }
    fun tick(delta: Long) {
        now += delta
        for(action in pending.filterValues { it <= now }.keys.toList()) {
            pending.remove(action)
            action.run()
        }
    }
}
class Handler(looper: Looper) {
    fun postDelayed(action: Runnable, delay: Long) = SystemClock.post(action, delay)
    fun removeCallbacks(action: Runnable) = SystemClock.remove(action)
}
KOTLIN
version=$(awk '$1=="versionCode" { print $2 }' app/build.gradle)
printf 'package com.chiaking.tv\nobject BuildConfig { const val VERSION_CODE = %d }\n' "$version" > "$tmp/BuildConfig.kt"
cat > "$tmp/Reproduction.kt" <<'KOTLIN'
package com.chiaking.tv.session
import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.chiaking.tv.common.settings.Preferences
import com.metallic.chiaki.lib.ControllerState

fun main() {
    com.chiaking.tv.platform.packs.DeviceProfiles.publish(com.chiaking.tv.platform.packs.ProfileFixture.installed)
    val installed = com.chiaking.tv.platform.packs.ProfileFixture.installed
    val remote = installed.active.single { it.key.type == com.chiaking.tv.platform.packs.PackType.PERIPHERAL }
    val key = remote.key
    fun remoteDevice(id: Int, buttons: Int) = InputDevice(id, remote.number("vid"), remote.number("pid"),
        remote.value("name") + " Keyboard",
        InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK, gameKeys = buttons)
    val live = remoteDevice(13, 0)
    val devices = com.chiaking.tv.platform.input.AndroidInputDevices
    for(library in listOf(installed, installed.withEnabled(key, false), installed, installed.without(key), installed)) {
        com.chiaking.tv.platform.packs.DeviceProfiles.publish(library)
        check((devices.classify(live).adapter != null) == (library === installed))
    }
    println("PASS remote cache: disable, remove and reinstall while the same device stays connected")
    for(buttons in listOf(0, 1, 6, -1, -2)) {
        val keyboard = remoteDevice(12, buttons)
        val role = com.chiaking.tv.platform.input.AndroidInputDevices.classify(keyboard)
        check(!role.isGamepad && (role.adapter != null) == (buttons == 0))
    }
    println("PASS remote interface: game keys without GAMEPAD, missing or denied key inventory never claim the mapping")
    val preferences = Preferences().apply { dpadAsController = true }
    val input = StreamInput(Context(), preferences)
    val primary = mutableListOf<ControllerState>()
    input.controllerStateChangedCallback = { primary += it.copy(touches = it.touches.map { t -> t.copy() }.toTypedArray()) }
    fun key(code: Int, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0, device: Int = 1) {
        val event = KeyEvent(action = action, keyCode = code, repeatCount = repeat, deviceId = device)
        if(!input.onHudComboKeyEvent(event)) input.dispatchKeyEvent(event)
    }
    fun touch(action: Int) = MotionEvent(source = InputDevice.SOURCE_TOUCHPAD,
        actionMasked = action, actionButton = MotionEvent.BUTTON_PRIMARY, points = listOf(15f to 30f))
    val held = MotionEvent(axes = mapOf(MotionEvent.AXIS_X to .7f, MotionEvent.AXIS_LTRIGGER to .5f))
    val l3 = KeyEvent.KEYCODE_BUTTON_THUMBL
    val r3 = KeyEvent.KEYCODE_BUTTON_THUMBR
    val cross = KeyEvent.KEYCODE_BUTTON_A
    fun neutral(state: ControllerState) = state.buttons == 0u && state.l2State == 0u.toUByte() &&
        state.leftX == 0.toShort() && state.touches.all { it.id < 0 }

    val observed = mutableListOf<Pair<Int,Int>>()
    input.primaryAxesObserved = { l, r -> observed += l to r }
    repeat(120) { i ->
        input.onGenericMotionEvent(MotionEvent(axes = mapOf(
            MotionEvent.AXIS_LTRIGGER to 1f, MotionEvent.AXIS_RTRIGGER to 1f,
            MotionEvent.AXIS_X to if(i % 2 == 0) .75f else -.75f)))
        if(i % 40 == 0) key(KeyEvent.KEYCODE_BUTTON_X)
        if(i % 40 == 30) key(KeyEvent.KEYCODE_BUTTON_X, KeyEvent.ACTION_UP)
        check((primary.last().buttons and ControllerState.BUTTON_BOX != 0u) == (i % 40 < 30))
        SystemClock.tick(10L)
    }
    check(observed.size == 120 && observed.all { it == (255 to 255) })
    check(primary.all { it.l2State.toInt() == 255 && it.r2State.toInt() == 255 })
    input.onGenericMotionEvent(MotionEvent())
    check(neutral(primary.last()) && primary.last().r2State.toInt() == 0 && observed.last() == (0 to 0))
    input.primaryAxesObserved = null
    println("PASS both triggers held across Square and stick changes, release only on neutral")

    // Digital mirror and analog axis can reach the UI in either order.
    for(left in listOf(true,false)) for(keyFirst in listOf(true,false)) {
        val game = StreamInput(Context(),Preferences())
        val moves = mutableListOf<Int>()
        val mirrors = mutableListOf<Pair<Boolean,Boolean>>()
        game.primaryTriggerMirrorObserved = { side, down -> mirrors += (side to down) }
        game.controllerStateChangedCallback = {
            val value = (if(left) it.l2State else it.r2State).toInt()
            if(value != (moves.lastOrNull() ?: 0)) moves += value
        }
        val axis = if(left) MotionEvent.AXIS_LTRIGGER else MotionEvent.AXIS_RTRIGGER
        val btn = if(left) KeyEvent.KEYCODE_BUTTON_L2 else KeyEvent.KEYCODE_BUTTON_R2
        val ranges = mapOf(axis to (0f to 1f))
        val pad = InputDevice(sources=InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, ranges=ranges)
        fun digital(action:Int) {
            val e=KeyEvent(action=action, keyCode=btn, pad=pad)
            if(!game.onHudComboKeyEvent(e)) check(game.dispatchKeyEvent(e))
        }
        fun pressure(v:Int) {
            check(game.onGenericMotionEvent(MotionEvent(axes=mapOf(axis to v/255f), ranges=ranges)))
        }
        if(keyFirst) digital(KeyEvent.ACTION_DOWN)
        pressure(19)
        if(!keyFirst) digital(KeyEvent.ACTION_DOWN)
        pressure(58); pressure(173); pressure(255)
        SystemClock.tick(800L)
        if(!keyFirst) digital(KeyEvent.ACTION_UP)
        pressure(47); pressure(0)
        if(keyFirst) digital(KeyEvent.ACTION_UP)
        println("trigger stream left=$left keyFirst=$keyFirst values=$moves")
        check(moves==listOf(19,58,173,255,47,0))
        check(mirrors==listOf(left to true,left to false))
    }
    println("PASS both analog triggers avoid false full presses on early DOWN and late UP")
    run {
        val game=StreamInput(Context(),Preferences())
        val l=MotionEvent.AXIS_BRAKE
        val r=MotionEvent.AXIS_RTRIGGER
        val ranges=mapOf(l to (0f to 1f),r to (0f to 1f))
        val sources=InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK
        val first=InputDevice(sources=sources,ranges=ranges)
        val second=InputDevice(id=2,sources=sources,ranges=ranges)
        val primaryValues=mutableListOf<Pair<Int,Int>>()
        val secondaryValues=mutableListOf<Int>()
        game.controllerStateChangedCallback={ primaryValues += it.l2State.toInt() to it.r2State.toInt() }
        game.slotStateChangedCallback={ slot,state -> check(slot==1);secondaryValues+=state.r2State.toInt() }
        fun key(pad:InputDevice,code:Int,action:Int=KeyEvent.ACTION_DOWN) {
            check(game.dispatchKeyEvent(KeyEvent(keyCode=code,deviceId=pad.id,pad=pad,action=action)))
        }
        fun move(left:Int,right:Int,device:Int=1) {
            check(game.onGenericMotionEvent(MotionEvent(deviceId=device,ranges=ranges,
                axes=mapOf(l to left/255f,r to right/255f))))
        }
        key(first,KeyEvent.KEYCODE_BUTTON_L2)
        move(210,0)
        key(second,KeyEvent.KEYCODE_BUTTON_R2)
        key(first,KeyEvent.KEYCODE_BUTTON_R2)
        move(210,19); move(0,35,2); move(210,193)
        key(first,KeyEvent.KEYCODE_BUTTON_X)
        key(first,KeyEvent.KEYCODE_BUTTON_X,KeyEvent.ACTION_UP)
        move(210,0); move(0,205,2)
        key(first,KeyEvent.KEYCODE_BUTTON_R2,KeyEvent.ACTION_UP)
        move(0,0,2)
        key(second,KeyEvent.KEYCODE_BUTTON_R2,KeyEvent.ACTION_UP)
        check(primaryValues.distinct()==listOf(210 to 0,210 to 19,210 to 193))
        check(primaryValues.last()==(210 to 0))
        check(secondaryValues==listOf(35,205,0))
        println("PASS climbing alternates hands without releasing the held side across Square and a second pad")
    }
    run {
        val game = StreamInput(Context(),Preferences())
        val states = mutableListOf<ControllerState>()
        game.controllerStateChangedCallback = { states += it.copy() }
        val l = MotionEvent.AXIS_LTRIGGER
        val r = MotionEvent.AXIS_GAS
        val ranges = mapOf(l to (0f to 1f), r to (0f to 1f))
        fun batch(t:Long) = MotionEvent(ranges=ranges, firstAt=t, history=listOf(
            mapOf(l to .25f, MotionEvent.AXIS_HAT_X to 1f), mapOf(l to 1f, r to .6f)))
        val start = SystemClock.uptimeMillis()
        game.onGenericMotionEvent(batch(start))
        check(states.map { it.l2State.toInt() } == listOf(64,255,0))
        check(states.map { it.r2State.toInt() } == listOf(0,153,0))
        check(states.all { it.buttons == 0u })
        SystemClock.tick(30L)
        game.blockInput(true); game.blockInput(false); states.clear()
        game.onGenericMotionEvent(batch(start))
        check(states.all { it.l2State.toInt()==0 && it.r2State.toInt()==0 })
        println("PASS batched fast trigger taps retain both axes without stale HUD samples or HAT input")
        game.requireAxisNeutral()
        states.clear()
        game.onGenericMotionEvent(MotionEvent(ranges=ranges, axes=mapOf(l to .6f, r to .8f),
            history=listOf(mapOf(l to .95f,r to .8f),mapOf(l to 0f,r to .8f),mapOf(l to .5f,r to .8f))))
        check(states.map { it.l2State.toInt() } == listOf(128,153))
        check(states.all { it.r2State.toInt()==0 })
        println("PASS per-side neutral rearm inside one batch never restores the held opposite trigger")
    }
    run {
        val game=StreamInput(Context(), Preferences())
        val range=mapOf(MotionEvent.AXIS_LTRIGGER to (0f to 1f))
        val sources=InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK
        val testPads=listOf(InputDevice(), InputDevice(sources=sources,ranges=range,isVirtual=true),
            InputDevice(sources=sources,ranges=range, vendorId=0), InputDevice(sources=sources,ranges=range, productId=android.view.ReplayPad.alternateProduct),
            InputDevice(sources=sources,ranges=mapOf(MotionEvent.AXIS_LTRIGGER to (0f to 0f))))
        for(pad in testPads) {
            for(action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                check(game.dispatchKeyEvent(KeyEvent(action=action, keyCode=KeyEvent.KEYCODE_BUTTON_L2, pad=pad)))
                check(game.controllerState.l2State.toInt()==if(action==KeyEvent.ACTION_DOWN)255 else 0)
            }
        }
        val one=InputDevice(sources=sources,ranges=range)
        check(game.dispatchKeyEvent(KeyEvent(keyCode=KeyEvent.KEYCODE_BUTTON_R2, pad=one)))
        check(game.controllerState.r2State.toInt()==255)
        println("PASS missing, invalid, name-only, virtual and other-model axes preserve the digital fallback")
    }

    key(cross)
    input.onGenericMotionEvent(held)
    input.onTouchpadEvent(touch(MotionEvent.ACTION_DOWN), captured = true)
    check(primary.last().buttons == ControllerState.BUTTON_CROSS && primary.last().l2State > 0u &&
        primary.last().leftX > 0 && primary.last().touches.any { it.id >= 0 })
    val before = primary.size
    input.blockInput(true) // Modal acceptance is independent of Android window focus.
    check(primary.size == before + 1 && neutral(primary.last()))
    key(cross, KeyEvent.ACTION_UP)
    input.blockInput(false)
    input.onTouchpadEvent(touch(MotionEvent.ACTION_MOVE), captured = true)
    input.onGenericMotionEvent(held) // Stale held snapshot after dismissal.
    key(cross, repeat = 1)
    check(neutral(input.controllerState))
    input.onGenericMotionEvent(MotionEvent())
    input.onGenericMotionEvent(held)
    check(input.controllerState.l2State > 0u)
    println("PASS modal with focus: button, trigger, stick, contact, held sample, repeat and neutral rearm")

    var toggles = 0
    input.hudToggleCallback = { toggles++; input.releasePrimaryControls(preserveChord = true) }
    key(l3)
    check(primary.last().buttons and ControllerState.BUTTON_L3 == 0u)
    input.requireAxisNeutral()
    input.releaseControls()
    key(r3)
    check(toggles == 0)
    key(r3, KeyEvent.ACTION_UP)
    key(r3)
    key(l3)
    check(toggles == 1 && neutral(input.controllerState))
    key(l3, repeat = 3)
    key(l3, KeyEvent.ACTION_UP)
    key(l3)
    check(toggles == 1)
    key(l3, KeyEvent.ACTION_UP)
    key(r3, KeyEvent.ACTION_UP)
    key(l3)
    SystemClock.tick(HudShortcut.WINDOW_MS)
    check(input.controllerState.buttons == ControllerState.BUTTON_L3)
    key(r3)
    check(toggles == 1 && input.controllerState.buttons and ControllerState.BUTTON_R3 != 0u)
    key(l3, KeyEvent.ACTION_UP)
    key(r3, KeyEvent.ACTION_UP)
    println("PASS focus/HUD: lost UP, reverse order chord, suppression through release, repeat and timeout")

    val sample = MotionEvent(deviceId = 2, axes = mapOf(MotionEvent.AXIS_HAT_X to 1f, MotionEvent.AXIS_HAT_Y to -1f))
    input.onGenericMotionEvent(MotionEvent(deviceId = 2), captureDpad = true)
    input.onGenericMotionEvent(sample, captureDpad = true) { _, _ -> error("Secondary drove HUD") }
    check(input.slotControllerState(1).buttons == (ControllerState.BUTTON_DPAD_RIGHT or ControllerState.BUTTON_DPAD_UP))
    key(KeyEvent.KEYCODE_DPAD_DOWN, device = 2)
    check(input.slotControllerState(1).buttons and ControllerState.BUTTON_DPAD_DOWN != 0u)
    input.releasePrimaryControls(preserveChord = true)
    check(input.slotControllerState(1).buttons and ControllerState.BUTTON_DPAD_RIGHT != 0u)
    input.padManager.changeSlots(mapOf(0 to 2))
    check(neutral(input.controllerState) && neutral(input.slotControllerState(1)))
    input.onGenericMotionEvent(sample)
    check(neutral(input.controllerState))
    println("PASS dual slots: secondary HAT and keys during HUD, primary switch neutral, old held hat gated")

    input.padManager.changeSlots(mapOf(0 to 3, 1 to 2))
    val ranges = mapOf(MotionEvent.AXIS_BRAKE to (-1f to 1f), MotionEvent.AXIS_GAS to (0f to 100f),
        MotionEvent.AXIS_RX to (-2f to 2f), MotionEvent.AXIS_RY to (-1f to 1f))
    input.onGenericMotionEvent(MotionEvent(deviceId = 3, ranges = ranges, axes = mapOf(
        MotionEvent.AXIS_BRAKE to -1f, MotionEvent.AXIS_GAS to 0f, MotionEvent.AXIS_RX to 0f)))
    check(neutral(input.controllerState))
    val fallback = MotionEvent(deviceId = 3, ranges = ranges, axes = mapOf(
        MotionEvent.AXIS_BRAKE to 0f, MotionEvent.AXIS_GAS to 100f,
        MotionEvent.AXIS_RX to 2f, MotionEvent.AXIS_RY to -1f))
    input.onGenericMotionEvent(fallback)
    check(input.controllerState.l2State.toInt() == 128 && input.controllerState.r2State.toInt() == 255 &&
        input.controllerState.rightX.toInt() == 32767 && input.controllerState.rightY.toInt() == -32767)
    input.padManager.changeSlots(mapOf(1 to 2))
    check(neutral(input.controllerState))
    println("PASS remapped axes and device replacement: BRAKE/GAS, RX/RY, range extremes and neutral")

    key(KeyEvent.KEYCODE_DPAD_LEFT, device = 10)
    key(KeyEvent.KEYCODE_DPAD_LEFT, device = 11)
    input.padManager.deviceRemovedCallback?.invoke(10)
    check(input.controllerState.buttons == ControllerState.BUTTON_DPAD_LEFT)
    input.padManager.deviceRemovedCallback?.invoke(11)
    check(neutral(input.controllerState))
    println("PASS remote device removal: overlapping physical sources release independently")

    input.padManager.changeSlots(mapOf(0 to 1, 1 to 2))
    val native = MotionEvent(source = InputDevice.SOURCE_TOUCHPAD or InputDevice.SOURCE_MOUSE,
        actionMasked = MotionEvent.ACTION_DOWN, points = listOf(10f to 50f))
    check(input.onTouchpadEvent(native, captured = true))
    check(input.diagnosticContactStatus(0).first == PadContactSource.ABSOLUTE && input.diagnosticContactStatus(0).second == 1)
    val first = primary.last().touches.single { it.id >= 0 }
    fun fingers(action: Int, x: Float, second: Boolean = false, index: Int = 0) =
        input.onTouchpadEvent(MotionEvent(source = InputDevice.SOURCE_TOUCHPAD,
            actionMasked = action, actionIndex = index,
            points = if(second) listOf(x to 50f, 70f to 20f) else listOf(x to 50f)), captured = true)
    for(x in listOf(25f, 50f, 90f)) {
        fingers(MotionEvent.ACTION_MOVE, x)
        val next = primary.last().touches.single { it.id >= 0 }
        check(next.id == first.id && next.x > first.x && next.y == first.y)
        check(primary.last().buttons and ControllerState.BUTTON_TOUCHPAD == 0u)
    }
    fingers(MotionEvent.ACTION_POINTER_DOWN, 90f, true, 1)
    check(primary.last().touches.count { it.id >= 0 } == 2)
    fingers(MotionEvent.ACTION_MOVE, 5f, true)
    check(primary.last().touches.single { it.id == first.id }.x < first.x)
    fingers(MotionEvent.ACTION_POINTER_UP, 5f, true, 1)
    check(primary.last().touches.single { it.id >= 0 }.id == first.id)
    fingers(MotionEvent.ACTION_UP, 5f)
    check(neutral(primary.last()))
    println("PASS captured swipe: continuous coordinates, dual contacts, release without a click")
    input.onTouchpadEvent(native, captured = true)
    input.onTouchpadEvent(touch(MotionEvent.ACTION_CANCEL), captured = true)
    check(input.diagnosticContactStatus(0).second == 0)
    val rel = MotionEvent(source = InputDevice.SOURCE_MOUSE_RELATIVE,
        axes = mapOf(MotionEvent.AXIS_X to 4f, MotionEvent.AXIS_Y to 3f))
    input.onTouchpadEvent(rel, captured = true)
    check(input.diagnosticContactStatus(0).first == PadContactSource.SIMULATED && input.diagnosticContactStatus(0).second == 1)
    SystemClock.tick(160)
    check(input.diagnosticContactStatus(0).second == 0 && neutral(input.controllerState))
    println("PASS combined mouse/touchpad and simulated relative contact reach protocol state")

    val alternate = com.chiaking.tv.common.settings.ControllerTemplate("Arcade",
        preferences.defaultControllerTuning().copy(mapping = mapOf(PadKey.CROSS to PadTarget.L1), invertLeftX = true))
    preferences.profiles = com.chiaking.tv.common.settings.ControllerProfiles(
        templates = listOf(alternate), players = mapOf(1 to "Arcade"))
    preferences.notifyProfileChange()
    key(cross, device = 2)
    check(input.slotControllerState(1).buttons == ControllerState.BUTTON_L1)
    input.onGenericMotionEvent(MotionEvent(deviceId = 2))
    input.onGenericMotionEvent(MotionEvent(deviceId = 2, axes = mapOf(MotionEvent.AXIS_X to 1f)))
    check(input.slotControllerState(1).leftX.toInt() == -32767)
    key(cross)
    check(input.controllerState.buttons == ControllerState.BUTTON_CROSS)
    input.releaseControls()
    preferences.immediate = true
    preferences.notifyProfileChange()
    key(l3)
    check(input.controllerState.buttons == ControllerState.BUTTON_L3)
    println("PASS live player config reaches each slot and immediate mode delivers the first key")

    val shoulder = StreamInput(Context(), Preferences().apply { menuShortcut = Preferences.MenuShortcut.SHOULDERS })
    val triggers = mutableListOf<ControllerState>()
    shoulder.controllerStateChangedCallback = { triggers += it }
    var shoulderToggles = 0
    shoulder.hudToggleCallback = { shoulderToggles++; shoulder.releasePrimaryControls(preserveChord = true) }
    fun shoulderKey(code: Int) {
        val event = KeyEvent(keyCode = code)
        if(!shoulder.onHudComboKeyEvent(event)) shoulder.dispatchKeyEvent(event)
    }
    fun analog(pressure: Float) = MotionEvent(axes = mapOf(
        MotionEvent.AXIS_LTRIGGER to pressure, MotionEvent.AXIS_RTRIGGER to pressure))
    shoulder.onGenericMotionEvent(analog(.3f))
    check(shoulder.controllerState.l2State == 0.toUByte())
    shoulderKey(KeyEvent.KEYCODE_BUTTON_L1)
    shoulderKey(KeyEvent.KEYCODE_BUTTON_R1)
    shoulder.onGenericMotionEvent(analog(.8f))
    check(shoulderToggles == 1 && triggers.all { it.l2State == 0.toUByte() && it.buttons == 0u })
    println("PASS mixed shoulder chord: partial trigger movement never leaks before the chord")
}
KOTLIN
cat > "$tmp/OutputContracts.kt" <<'KOTLIN'
package com.chiaking.tv.platform.controller
internal interface ControllerUsbExtension
internal interface WirelessFeedbackExtension
KOTLIN
"$jdk/bin/java" -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
  -classpath "$cp" -d "$tmp/test.jar" -opt-in=kotlin.ExperimentalUnsignedTypes \
  "$tmp"/*.kt "$src"/{PadBindings,HudShortcut,RemoteBackPress,PadDeviceInfo,PadSlots,GamepadMotion,CoopJoinRequests,StreamInput,PadContacts,StreamInputDiagnostics,StreamInputOwnership,StreamAttemptOwner,LanRetryPolicy,ControllerRouting}.kt \
  "$base/platform/controller/AndroidTriggerSources.kt" \
  "$base/platform/input"/{InputSnapshot,AndroidInputDevices,RemoteAdapter,RemoteInputExtensions,TvPointerAdapter,ControllerInputExtension,ControllerInputExtensions}.kt \
  "$base/platform/packs"/{DeviceProvider,DeviceProfile,DeviceProfiles,SignedProfiles,ProfileLibrary}.kt "$suite/platform/packs/ProfileFixture.kt" \
  "$base/platform/compat"/{HardwareRule,HostPlatform,AndroidHostPlatform,HostExtensions,ControllerPackages,ExtensionProfiles}.kt "$base/platform/network/HostNetworkRule.kt" \
  "$extensions"/peripherals/*/src/main/"$devices"/remote/profiles/*.kt \
  "$extensions"/hosts/*/src/main/"$devices"/host/profiles/*.kt \
  "$pad_code"/*{InputExtension,FeedbackFormat,Models}.kt \
  "$pad/test/tools"/fixtures/{InputOnly,ReplayPad}.kt "$base/ui/screens/stream"/{FrameCadence,HudHatState}.kt \
  "$base/common/settings/ControllerProfiles.kt" "$base/common/AudioRoutePlan.kt" \
  "$base/core/routing"/{AudioEndpoints,StreamAccess}.kt "$test/core/routing/DeviceRoutingTest.kt" \
  app/src/main/java/com/metallic/chiaki/lib/HolepunchHandshake.kt \
  app/src/test/java/com/metallic/chiaki/lib/HolepunchHandshakeTest.kt \
  "$suite/platform/input/InputSeparationTest.kt" \
  "$suite/session"/{ControllerInputTest,PrimaryPadTest}.kt "$test/session"/{PcmFixture,PadSlotsTest,GamepadMotionTest,InputOwnershipTest,ControllerMappingTest,FeedbackForegroundTest}.kt \
  "$test/ui/screens/stream"/{FrameCadenceTest,HudHatStateTest}.kt
"$jdk/bin/java" -cp "$tmp/test.jar:$cp" org.junit.runner.JUnitCore \
  com.chiaking.tv.platform.input.InputSeparationTest \
  com.chiaking.tv.core.routing.DeviceRoutingTest \
  com.metallic.chiaki.lib.HolepunchHandshakeTest \
  com.chiaking.tv.session.{ControllerInputTest,PrimaryPadTest,PadSlotsTest,GamepadMotionTest,InputOwnershipTest,ControllerMappingTest,FeedbackForegroundTest} \
  com.chiaking.tv.ui.screens.stream.{FrameCadenceTest,HudHatStateTest}
"$jdk/bin/java" -cp "$tmp/test.jar:$cp" com.chiaking.tv.session.ReproductionKt
