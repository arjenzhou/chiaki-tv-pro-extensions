// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
import com.chiaking.tv.platform.extensions.controller.dualsense.ReportChecks;
import com.chiaking.tv.session.HostFeedback;

/** Controller-specific assertions run after the common JNI decoding checks. */
public final class ControllerReportChecks implements FeedbackBridge.ReportCheck {
    @Override public void verify(HostFeedback.Triggers pair, int mask, byte[] data, int prefix) {
        ReportChecks.verify(pair, mask, data, prefix);
    }
}
