package com.piksy.app;

final class CaptionStyle {
    final int look;
    final int percent;
    final int position;

    CaptionStyle(int look, int position, int percent) {
        this.look = Math.max(0, Math.min(3, look));
        this.position = Math.max(0, Math.min(2, position));
        this.percent = Math.max(60, Math.min(180, percent));
    }

    float anchorY() {
        if (this.position == 2) {
            return 0.65f;
        }
        return this.position == 1 ? 0.0f : -0.65f;
    }

    int textSize() {
        return Math.round((this.percent * 36) / 100.0f);
    }
}
