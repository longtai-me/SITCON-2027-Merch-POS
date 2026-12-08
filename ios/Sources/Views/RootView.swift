import SwiftUI
import UIKit

struct ToastOverlayModifier: ViewModifier {
    @ObservedObject var store: POSStore

    func body(content: Content) -> some View {
        ZStack(alignment: .top) {
            content
            if let toast = store.toast {
                ToastView(banner: toast)
                    .padding(.top, 8)
                    .padding(.horizontal, 16)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .zIndex(999)
                    .onTapGesture {
                        withAnimation(.easeInOut(duration: 0.15)) {
                            store.toast = nil
                        }
                    }
            }
        }
    }
}

extension View {
    func toastOverlay(store: POSStore) -> some View {
        modifier(ToastOverlayModifier(store: store))
    }

    /// Custom ScrollViews (結帳、紀錄) look like List/Form (報表、設定) under the floating tab bar: on iOS 26 a plain
    /// ScrollView fades its content to white above the tab bar, hiding the gaps between cards.
    @ViewBuilder
    func softScrollEdges() -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            scrollEdgeEffectHidden(true, for: .bottom)
        } else {
            self
        }
        #else
        self
        #endif
    }
}

/// App launch screen: the system launch screen (LaunchBackground + LaunchLogo centred in the safe area) continued
/// in SwiftUI with the 收銀端 badge and a spinner, so the logo does not jump when the app takes over.
struct SplashView: View {
    var body: some View {
        ZStack {
            Color("LaunchBackground").ignoresSafeArea()
            Image("LaunchLogo")
                .overlay(alignment: .bottom) {
                    VStack(spacing: 18) {
                        Text("收銀端")
                            .font(.subheadline.weight(.bold))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 4)
                            .background(Color.accentColor)
                            .clipShape(Capsule())
                        ProgressView()
                    }
                    .fixedSize()
                    .offset(y: 84)
                }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("SITCON 收銀端 載入中")
    }
}

struct RootView: View {
    @EnvironmentObject private var store: POSStore

    var body: some View {
        Group {
            switch store.authStage {
            case .authenticated:
                MainTabView()
            default:
                ConnectAuthView()
            }
        }
        .toastOverlay(store: store)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("完成") {
                    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                }
                .font(.body.weight(.semibold))
            }
        }
        .sheet(isPresented: Binding(
            get: { store.pendingCertPrompt != nil },
            set: {
                if !$0 && store.pendingCertPrompt != nil {
                    store.pendingCertPrompt = nil
                    if store.authStage == .authenticated {
                        store.showToast("尚未信任主機憑證，請點上方「立即重連」重新核對", isError: true)
                    }
                }
            }
        )) {
            if let cert = store.pendingCertPrompt {
                TLSCertConfirmSheet(cert: cert)
                    .environmentObject(store)
                    .toastOverlay(store: store)
            }
        }
        .sheet(item: $store.pendingStubOrder) { order in
            StubPrintCountdownSheet(order: order)
                .environmentObject(store)
                .toastOverlay(store: store)
        }
        .alert(
            "列印完成，是否立即交班？",
            isPresented: Binding(
                get: { store.pendingHandover != nil },
                set: { if !$0 { store.pendingHandover = nil } }
            ),
            presenting: store.pendingHandover
        ) { prompt in
            Button("立即交班（→ \(prompt.nextShift)）", role: .destructive) {
                Task { await store.confirmHandover() }
            }
            Button("暫不交班", role: .cancel) {
                store.pendingHandover = nil
            }
        } message: { prompt in
            Text("確認將目前班別由「\(prompt.prevShift)」切換至「\(prompt.nextShift)」？交班後新結帳訂單將歸入 \(prompt.nextShift)。")
        }
        .alert(
            "名牌無效",
            isPresented: Binding(
                get: { store.pendingBadgeError != nil },
                set: { if !$0 { store.pendingBadgeError = nil } }
            )
        ) {
            Button("重新感應", role: .cancel) {
                store.pendingBadgeError = nil
            }
        } message: {
            Text(store.pendingBadgeError ?? "")
        }
    }
}

struct MainTabView: View {
    @EnvironmentObject private var store: POSStore
#if DEBUG
    @State private var activeTab: Int = 0
#else
    @State private var activeTab: Int = 0
#endif

    var body: some View {
        VStack(spacing: 0) {
            POSHeaderBar()
            if store.isOffline {
                POSOfflineBanner()
            }
            if let activity = store.printActivity {
                PrintProgressBanner(activity: activity)
                    .transition(.move(edge: .top).combined(with: .opacity))
            }
            TabView(selection: $activeTab) {
                CheckoutView()
                    .tag(0)
                    .tabItem {
                        Label("結帳", systemImage: "cart.fill")
                    }

                OrdersView()
                    .tag(1)
                    .tabItem {
                        Label("紀錄", systemImage: "list.bullet.rectangle.portrait")
                    }

                ReportView()
                    .tag(2)
                    .tabItem {
                        Label("報表", systemImage: "chart.bar.doc.horizontal")
                    }

                SettingsView()
                    .tag(3)
                    .tabItem {
                        Label("設定", systemImage: "gearshape.fill")
                    }
            }
            .disabled(store.isSubmittingCheckout)
        }
        .animation(.easeInOut(duration: 0.2), value: store.printActivity == nil)
    }
}

/// Unified Pixel 10-style header bar across all 4 tabs:
/// SITCON brand + 「收銀端」 badge on left, shift · terminal · staff & printer status on right.
struct POSHeaderBar: View {
    @EnvironmentObject private var store: POSStore

    var body: some View {
        HStack(spacing: 10) {
            HStack(spacing: 6) {
                Text("SITCON")
                    .font(.headline.weight(.heavy))
                    .foregroundStyle(Color.accentColor)
                Text("收銀端")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(Color.accentColor)
                    .clipShape(Capsule())
            }

            Spacer(minLength: 4)

            HStack(spacing: 6) {
                Circle()
                    .fill(store.isOffline ? Color.red : Color.accentColor)
                    .frame(width: 7, height: 7)
                Text("\(store.currentShift) · \(store.currentStaff.name.isEmpty ? "收銀員" : store.currentStaff.name)")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                Image(systemName: "printer.fill")
                    .font(.caption2)
                    .foregroundStyle((store.usesLocalBle ? (store.b1NfcConnectedName != nil) : (store.info?.printer?.connected ?? false)) ? Color.accentColor : Color.orange)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(Color(.secondarySystemBackground))
            .clipShape(Capsule())
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(Color(.systemBackground))
        .overlay(alignment: .bottom) { Divider() }
    }
}

/// Shown under the header while anything prints; print buttons are disabled meanwhile (`store.isPrintBusy`).
struct PrintProgressBanner: View {
    let activity: POSStore.PrintActivity

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                if activity.fraction == nil {
                    ProgressView()
                        .controlSize(.mini)
                } else {
                    Image(systemName: "printer.fill")
                }
                Text("正在列印\(activity.label)…")
                    .lineLimit(1)
                Spacer(minLength: 4)
                if let f = activity.fraction {
                    Text("\(Int((f * 100).rounded()))%")
                        .monospacedDigit()
                }
            }
            .font(.caption.weight(.semibold))
            .foregroundStyle(Color.accentColor)
            if let f = activity.fraction {
                ProgressView(value: f)
                    .animation(.easeOut(duration: 0.2), value: f)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(Color.accentColor.opacity(0.08))
        .overlay(alignment: .bottom) { Divider() }
        .accessibilityElement(children: .combine)
    }
}

struct POSOfflineBanner: View {
    @EnvironmentObject private var store: POSStore

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "wifi.slash")
                .font(.caption.weight(.bold))
            Text("與 NB55 主機離線，已鎖定結帳")
                .font(.caption.weight(.semibold))
            Spacer()
            Button("立即重連") {
                Task { await store.reconnectNow(silent: false) }
            }
            .font(.caption.weight(.bold))
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(Color.white.opacity(0.22))
            .clipShape(Capsule())
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(Color.red)
    }
}

struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

struct ToastView: View {
    let banner: ToastBanner

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: banner.isError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                .foregroundStyle(.white)
            Text(banner.message)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.white)
                .multilineTextAlignment(.leading)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .background(banner.isError ? Color.red.opacity(0.92) : Color.accentColor.opacity(0.95))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .shadow(color: .black.opacity(0.18), radius: 8, y: 4)
    }
}

// MARK: - TLS Certificate Fingerprint Confirmation Sheet

struct TLSCertConfirmSheet: View {
    @EnvironmentObject private var store: POSStore
    let cert: TLSUntrustedCertInfo

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                HStack(spacing: 12) {
                    Image(systemName: cert.isMismatch ? "exclamationmark.shield.fill" : "lock.shield.fill")
                        .font(.system(size: 36))
                        .foregroundStyle(cert.isMismatch ? .red : .accentColor)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(cert.isMismatch ? "警告：主機憑證指紋已變更" : "首次連線憑證驗證")
                            .font(.headline)
                        Text("主機：\(cert.host)")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }

                Text("請核對 NB55 手持機螢幕上顯示的 TLS SHA-256 憑證指紋。確認一致後點擊下方按鈕綁定信任，之後每次連線都會自動嚴格驗證此指紋，無需安裝描述檔。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)

                VStack(alignment: .leading, spacing: 8) {
                    Text("伺服器提供的 SHA-256 指紋")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    Text(cert.fingerprint)
                        .font(.system(.footnote, design: .monospaced))
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color(.secondarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                        .textSelection(.enabled)
                }

                if let expected = cert.expectedFingerprint, cert.isMismatch {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("先前已綁定的指紋")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.red)
                        Text(expected)
                            .font(.system(.caption2, design: .monospaced))
                            .foregroundStyle(.secondary)
                            .padding(10)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color.red.opacity(0.08))
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                }

                Spacer()

                VStack(spacing: 10) {
                    Button {
                        Task { await store.trustPendingCertificateAndRetry() }
                    } label: {
                        Text(cert.isMismatch ? "確認為新憑證，更新綁定並連線" : "指紋一致，信任此主機並連線")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 14)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(cert.isMismatch ? .orange : .accentColor)

                    Button("取消連線", role: .cancel) {
                        store.pendingCertPrompt = nil
                        if store.authStage == .authenticated {
                            store.showToast("尚未信任主機憑證，請點上方「立即重連」重新核對", isError: true)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                }
                }
                .padding(20)
            }
            .navigationTitle("HTTPS 憑證綁定")
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents(cert.isMismatch ? [.large] : [.fraction(0.72), .large])
    }
}

// MARK: - 10-Second Auto-Print Stub Countdown Sheet (aligned with NB55 & Web POS v2.5.2)

struct StubPrintCountdownSheet: View {
    @EnvironmentObject private var store: POSStore
    let order: POSOrder

    @State private var remaining = 10
    @State private var isPrinting = false
    @State private var timerTask: Task<Void, Never>?

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                Image(systemName: "printer.fill")
                    .font(.system(size: 44))
                    .foregroundStyle(Color.accentColor)

                VStack(spacing: 6) {
                    Text("撕下收執聯後列印存根聯")
                        .font(.title3.weight(.bold))
                    Text("單號 \(order.no) · \(POSFormat.currency(order.total))")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    Text("\(remaining) 秒後將自動透過 NB55 列印存根聯")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.top, 4)
                }

                VStack(spacing: 10) {
                    Button {
                        triggerPrint()
                    } label: {
                        HStack {
                            if isPrinting {
                                ProgressView().tint(.white)
                            }
                            Text(isPrinting ? "列印中…" : "立即列印存根聯（\(remaining)）")
                                .font(.headline)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(isPrinting)

                    Button("略過不印", role: .cancel) {
                        cancelAndClose()
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                    .disabled(isPrinting)
                }
                }
                .padding(24)
            }
            .navigationTitle("列印存根聯")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear {
                startCountdown()
            }
            .onDisappear {
                timerTask?.cancel()
            }
        }
        .presentationDetents([.medium])
    }

    private func startCountdown() {
        timerTask?.cancel()
        timerTask = Task {
            while remaining > 0 && !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled else { return }
                remaining -= 1
            }
            if !Task.isCancelled && !isPrinting {
                triggerPrint()
            }
        }
    }

    private func triggerPrint() {
        timerTask?.cancel()
        guard !isPrinting else { return }
        isPrinting = true
        Task {
            _ = await store.printOrder(id: order.id, label: "存根聯")
            isPrinting = false
            store.pendingStubOrder = nil
        }
    }

    private func cancelAndClose() {
        timerTask?.cancel()
        store.pendingStubOrder = nil
    }
}
