package org.mkxpz.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.util.SparseArray;
import android.view.DisplayCutout;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;

import org.libsdl.app.SDLActivity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * On-screen gamepad: a 4-way pad at the lower left, A B X Y at the lower right, L and R at the top.
 * It presses the keys of the engine's default keyboard bindings.
 */
final class TouchControlsView extends View {
    // Sizes, as parts of the screen height
    private static final float MARGIN = 0.035f;
    private static final float BOTTOM_MARGIN = 0.06f;
    private static final float PAD_RADIUS = 0.22f;
    private static final float PAD_ARM_WIDTH = 0.145f;
    private static final float PAD_DEAD_ZONE = 0.035f;
    private static final float BUTTON_RADIUS = 0.085f;
    private static final float BUTTON_DISTANCE = 0.145f; // From the middle of the diamond
    private static final float SHOULDER_WIDTH = 0.2f;
    private static final float SHOULDER_HEIGHT = 0.09f;
    private static final float TOUCH_SLOP = 0.012f; // Around a control, for the finger that lands on it
    private static final float RELEASE_SLOP = 0.03f; // Around a button, for the finger that holds it

    /** To turn, the new axis of the finger must win by this much: no flicker on the diagonals. */
    private static final float TURN_RATIO = 1.15f;

    private static final int FILL = 0x4dffffff;
    private static final int FILL_PRESSED = 0xa6ffffff;
    private static final int OUTLINE = 0x99ffffff;
    private static final int OUTLINE_SHADOW = 0x40000000;
    private static final int LETTER = 0xe6ffffff;
    private static final int LETTER_SHADOW = 0x99000000;

    /** A round button or a pill. */
    private static final class Button {
        final String letter;
        final int key;
        final RectF bounds = new RectF();
        int fingers;

        Button(String letter, int key) {
            this.letter = letter;
            this.key = key;
        }

        void place(float centerX, float centerY, float width, float height) {
            bounds.set(centerX - width / 2, centerY - height / 2, centerX + width / 2, centerY + height / 2);
        }

        /** The shape is the set of points at most height / 2 away from a horizontal segment (a point for a circle). */
        boolean contains(float x, float y, float slop) {
            float radius = bounds.height() / 2;
            float nearest = Math.max(bounds.left + radius, Math.min(bounds.right - radius, x));
            return Math.hypot(x - nearest, y - bounds.centerY()) <= radius + slop;
        }
    }

    /** What a finger that landed on this view is doing. Nothing at all: a second finger on the pad. */
    private static final class Finger {
        Button button; // The one it landed on
        boolean pressing; // Still on this button
        boolean steering; // It holds the pad
        boolean forSdl; // It landed on SDL's surface underneath
    }

    private static final int UP = 0;
    private static final int RIGHT = 1;
    private static final int DOWN = 2;
    private static final int LEFT = 3;
    private static final int NONE = -1;
    private static final int[] DIRECTION_KEYS = {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT
    };

    private final Button a = new Button("A", KeyEvent.KEYCODE_C); // Use
    private final Button b = new Button("B", KeyEvent.KEYCODE_X); // Back, run
    private final Button x = new Button("X", KeyEvent.KEYCODE_Z); // Action
    private final Button y = new Button("Y", KeyEvent.KEYCODE_D); // Special
    private final Button l = new Button("L", KeyEvent.KEYCODE_A); // Page up
    private final Button r = new Button("R", KeyEvent.KEYCODE_S); // Page down
    private final Button[] buttons = { a, b, x, y, l, r };

    /** The size, the cutout and the corners that the controls were last placed for. */
    private int[] placedOn;
    private float unit;
    private float padX;
    private float padY;
    private int direction = NONE;
    private boolean padHeld;
    private final Path padShape = new Path();
    private final Path padArm = new Path(); // The upper one
    private final Path padArrow = new Path(); // The upper one

    private final SparseArray<Finger> fingers = new SparseArray<Finger>();
    private boolean shown = true;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    TouchControlsView(Context context) {
        super(context);
        outline.setStyle(Paint.Style.STROKE);
        text.setColor(LETTER);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    /** Hides the controls until the next touch. */
    void hide() {
        if (shown) {
            releaseAll();
            shown = false;
            invalidate();
        }
    }

    /** Releases every control. The fingers that are still down do nothing until they are lifted. */
    void releaseAll() {
        for (int i = fingers.size() - 1; i >= 0; i--) {
            Finger finger = fingers.valueAt(i);
            if (finger.pressing) {
                setPressing(finger, false);
            }
            if (!finger.forSdl) {
                fingers.removeAt(i);
            }
        }
        padHeld = false;
        setDirection(NONE);
    }

    // Layout

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        place();
    }

    /** Also called when the phone is turned over: the camera changes side but the size stays the same. */
    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        place();
        return super.onApplyWindowInsets(insets);
    }

    private void place() {
        int left = 0;
        int right = 0;
        int top = 0;
        int bottom = 0;
        WindowInsets insets = getRootWindowInsets();
        if (insets != null && Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                left = cutout.getSafeInsetLeft();
                right = cutout.getSafeInsetRight();
                top = cutout.getSafeInsetTop();
                bottom = cutout.getSafeInsetBottom();
            }
        }
        int corner = 0;
        if (insets != null && Build.VERSION.SDK_INT >= 31) {
            for (int position : new int[] { RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT }) {
                RoundedCorner rounded = insets.getRoundedCorner(position);
                if (rounded != null) {
                    corner = Math.max(corner, rounded.getRadius());
                }
            }
        }

        int[] screen = { getWidth(), getHeight(), left, right, top, bottom, corner };
        if (getWidth() == 0 || getHeight() == 0 || Arrays.equals(screen, placedOn)) {
            return; // Android tells the insets again for many reasons: the player keeps what they hold
        }
        placedOn = screen;
        releaseAll();

        float width = getWidth();
        float height = getHeight();
        unit = Math.min(height, width * 9 / 16);
        float margin = MARGIN * unit;
        // At this distance from both edges, a point is inside of the rounded corner (1 - 1 / sqrt(2) = 0.29).
        // It only matters for the pills: the pad and the buttons are round and leave the lower corners free.
        float cornerMargin = Math.max(margin, 0.3f * corner);

        float half = Math.max(PAD_RADIUS, BUTTON_DISTANCE + BUTTON_RADIUS) * unit;
        padX = left + margin + PAD_RADIUS * unit;
        padY = height - bottom - BOTTOM_MARGIN * unit - half;

        float distance = BUTTON_DISTANCE * unit;
        float diameter = 2 * BUTTON_RADIUS * unit;
        float centerX = width - right - margin - (BUTTON_DISTANCE + BUTTON_RADIUS) * unit;
        a.place(centerX + distance, padY, diameter, diameter);
        b.place(centerX, padY + distance, diameter, diameter);
        x.place(centerX, padY - distance, diameter, diameter);
        y.place(centerX - distance, padY, diameter, diameter);

        float shoulderWidth = SHOULDER_WIDTH * unit;
        float shoulderHeight = SHOULDER_HEIGHT * unit;
        float shoulderY = top + cornerMargin + shoulderHeight / 2;
        l.place(left + cornerMargin + shoulderWidth / 2, shoulderY, shoulderWidth, shoulderHeight);
        r.place(width - right - cornerMargin - shoulderWidth / 2, shoulderY, shoulderWidth, shoulderHeight);

        float length = PAD_RADIUS * unit;
        float arm = PAD_ARM_WIDTH / 2 * unit;
        float round = 0.03f * unit;
        padShape.reset();
        padShape.addRoundRect(new RectF(-arm, -length, arm, length), round, round, Path.Direction.CW);
        Path horizontal = new Path();
        horizontal.addRoundRect(new RectF(-length, -arm, length, arm), round, round, Path.Direction.CW);
        padShape.op(horizontal, Path.Op.UNION);
        padArm.reset();
        padArm.addRoundRect(new RectF(-arm, -length, arm, -arm), round, round, Path.Direction.CW);
        float arrow = 0.035f * unit;
        float middle = -(length + arm) / 2;
        padArrow.reset();
        padArrow.moveTo(0, middle - arrow * 0.6f);
        padArrow.lineTo(arrow, middle + arrow * 0.6f);
        padArrow.lineTo(-arrow, middle + arrow * 0.6f);
        padArrow.close();

        if (Build.VERSION.SDK_INT >= 29) {
            // The pad is where a swipe from the edge means Back, and the buttons too
            List<Rect> areas = new ArrayList<Rect>();
            areas.add(new Rect(0, (int) (padY - half), (int) (padX + half), (int) (padY + half)));
            areas.add(new Rect((int) (centerX - half), (int) (padY - half), (int) width, (int) (padY + half)));
            areas.add(new Rect(0, 0, (int) l.bounds.right, (int) l.bounds.bottom));
            areas.add(new Rect((int) r.bounds.left, 0, (int) width, (int) r.bounds.bottom));
            setSystemGestureExclusionRects(areas);
        }
        invalidate();
    }

    // Touch

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return false;
        }
        int index = event.getActionIndex();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                releaseAll();
                fingers.clear();
                if (!shown) {
                    shown = true;
                    invalidate();
                    return false; // The player did not see what was under the finger
                }
                return land(event, index);
            case MotionEvent.ACTION_POINTER_DOWN:
                if (!land(event, index)) {
                    // Android gives us every finger that lands while one is on a control. Pass this one on.
                    Finger finger = new Finger();
                    finger.forSdl = true;
                    fingers.put(event.getPointerId(index), finger);
                    sendToSdl(event, index, MotionEvent.ACTION_DOWN);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    move(event, i);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                lift(event, index);
                return true;
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    lift(event, i);
                }
                releaseAll();
                return true;
            default:
                return false;
        }
    }

    /** A finger lands. False when it is not on a control. */
    private boolean land(MotionEvent event, int index) {
        float touchX = event.getX(index);
        float touchY = event.getY(index);
        Finger finger = null;
        for (Button button : buttons) {
            if (button.contains(touchX, touchY, TOUCH_SLOP * unit)) {
                finger = new Finger();
                finger.button = button;
                setPressing(finger, true);
                break;
            }
        }
        if (finger == null && Math.hypot(touchX - padX, touchY - padY) <= (PAD_RADIUS + TOUCH_SLOP) * unit) {
            finger = new Finger();
            finger.steering = !padHeld;
            if (finger.steering) {
                padHeld = true;
                steer(touchX, touchY);
            }
        }
        if (finger == null) {
            return false;
        }
        fingers.put(event.getPointerId(index), finger);
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        return true;
    }

    private void move(MotionEvent event, int index) {
        Finger finger = fingers.get(event.getPointerId(index));
        if (finger == null) {
            return;
        }
        float touchX = event.getX(index);
        float touchY = event.getY(index);
        if (finger.button != null) {
            // It presses again if it comes back, within a tighter limit so that it cannot flicker
            float slop = finger.pressing ? RELEASE_SLOP : 0;
            boolean inside = finger.button.contains(touchX, touchY, slop * unit);
            if (inside != finger.pressing) {
                setPressing(finger, inside);
            }
        } else if (finger.steering) {
            steer(touchX, touchY);
        } else if (finger.forSdl) {
            sendToSdl(event, index, MotionEvent.ACTION_MOVE);
        }
    }

    private void lift(MotionEvent event, int index) {
        int id = event.getPointerId(index);
        Finger finger = fingers.get(id);
        if (finger == null) {
            return;
        }
        fingers.remove(id);
        if (finger.button != null) {
            if (finger.pressing) {
                setPressing(finger, false);
            }
        } else if (finger.steering) {
            padHeld = false;
            setDirection(NONE);
        } else if (finger.forSdl) {
            sendToSdl(event, index, MotionEvent.ACTION_UP);
        }
    }

    private void setPressing(Finger finger, boolean pressing) {
        finger.pressing = pressing;
        finger.button.fingers += pressing ? 1 : -1;
        if (pressing) {
            GameKeys.press(finger.button.key);
        } else {
            GameKeys.release(finger.button.key);
        }
        invalidate();
    }

    private void steer(float touchX, float touchY) {
        float dx = touchX - padX;
        float dy = touchY - padY;
        if (Math.hypot(dx, dy) < PAD_DEAD_ZONE * unit) {
            setDirection(NONE);
            return;
        }
        float horizontal = Math.abs(dx);
        float vertical = Math.abs(dy);
        if (direction == LEFT || direction == RIGHT) {
            horizontal *= TURN_RATIO;
        } else if (direction != NONE) {
            vertical *= TURN_RATIO;
        }
        if (horizontal > vertical) {
            setDirection(dx < 0 ? LEFT : RIGHT);
        } else {
            setDirection(dy < 0 ? UP : DOWN);
        }
    }

    private void setDirection(int newDirection) {
        if (newDirection == direction) {
            return;
        }
        if (direction != NONE) {
            GameKeys.release(DIRECTION_KEYS[direction]);
        }
        direction = newDirection;
        if (direction != NONE) {
            GameKeys.press(DIRECTION_KEYS[direction]);
        }
        invalidate();
    }

    /** Does what SDLSurface.onTouch() does. SDL's surface has the size of this view. */
    private void sendToSdl(MotionEvent event, int index, int action) {
        int device = event.getDeviceId();
        SDLActivity.onNativeTouch(device < 0 ? device - 1 : device, event.getPointerId(index), action,
                event.getX(index) / getWidth(), event.getY(index) / getHeight(),
                Math.min(1, event.getPressure(index)));
    }

    // Drawing

    @Override
    protected void onDraw(Canvas canvas) {
        if (!shown || unit == 0) {
            return;
        }
        canvas.save();
        canvas.translate(padX, padY);
        fill.setColor(FILL);
        canvas.drawPath(padShape, fill);
        prepareOutlineShadow();
        canvas.drawPath(padShape, outline);
        prepareOutline();
        canvas.drawPath(padShape, outline);
        for (int i = 0; i < DIRECTION_KEYS.length; i++) {
            if (i == direction) {
                fill.setColor(FILL_PRESSED);
                canvas.drawPath(padArm, fill);
            }
            fill.setColor(LETTER);
            canvas.drawPath(padArrow, fill);
            canvas.rotate(90);
        }
        canvas.restore();

        for (Button button : buttons) {
            RectF bounds = button.bounds;
            float radius = bounds.height() / 2;
            fill.setColor(button.fingers > 0 ? FILL_PRESSED : FILL);
            canvas.drawRoundRect(bounds, radius, radius, fill);
            prepareOutlineShadow();
            canvas.drawRoundRect(bounds, radius, radius, outline);
            prepareOutline();
            canvas.drawRoundRect(bounds, radius, radius, outline);
            text.setTextSize(Math.min(0.075f * unit, 0.7f * bounds.height()));
            text.setShadowLayer(0.008f * unit, 0, 0.002f * unit, LETTER_SHADOW);
            canvas.drawText(button.letter, bounds.centerX(),
                    bounds.centerY() - (text.ascent() + text.descent()) / 2, text);
        }
    }

    /** A dark halo, without which the outline vanishes over a light picture. */
    private void prepareOutlineShadow() {
        outline.setColor(OUTLINE_SHADOW);
        outline.setStrokeWidth(0.011f * unit);
    }

    private void prepareOutline() {
        outline.setColor(OUTLINE);
        outline.setStrokeWidth(0.004f * unit);
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseAll();
        super.onDetachedFromWindow();
    }
}
