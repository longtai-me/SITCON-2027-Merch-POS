import SwiftUI

struct ConnectAuthView: View {
    @EnvironmentObject private var store: POSStore
    @State private var pinInput = ""

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                    // Header Brand
                    VStack(spacing: 10) {
                        Image(systemName: "bag.fill.badge.plus")
                            .font(.system(size: 46))
                            .foregroundStyle(Color.accentColor)
                            .padding(16)
                            .background(Color.accentColor.opacity(0.12))
                            .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))

                        Text("SITCON 2027 紀念品 POS")
                            .font(.title2.weight(.bold))
                        Text("iOS 原生收銀端 · 支援區網自動探索與 TLS 指紋綁定")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.top, 16)

                    switch store.authStage {
                    case .connect:
                        DiscoveredHostsCardView(lanBrowser: store.lanBrowser)
                        connectCard
                    case .pinRequired:
                        pinCard
                    case .approvalRequired(_, let code, let clientIp):
                        approvalCard(code: code, clientIp: clientIp)
                    case .authenticated:
                        EmptyView()
                    }
                }
                .padding(.horizontal, 20)
                .padding(.bottom, 32)
                .frame(maxWidth: 520)
                .frame(maxWidth: .infinity)
            }
            .background(Color(.systemGroupedBackground))
            .navigationBarTitleDisplayMode(.inline)
            .onAppear {
                if store.authStage == .connect {
                    store.lanBrowser.start(preferredURL: store.serverURL)
                }
            }
            .onChange(of: store.authStage) { stage in
                if stage == .connect {
                    store.lanBrowser.start(preferredURL: store.serverURL)
                } else {
                    store.lanBrowser.stop()
                }
            }
            .onDisappear {
                store.lanBrowser.stop()
            }
        }
    }

    // MARK: - Bonjour Auto-Discovery Card (observes nested LANHostBrowser)

    private struct DiscoveredHostsCardView: View {
        @EnvironmentObject private var store: POSStore
        @ObservedObject var lanBrowser: LANHostBrowser

        var body: some View {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Label("自動偵測現場 NB55 主機", systemImage: "bonjour")
                        .font(.subheadline.weight(.bold))
                    Spacer()
                    Button {
                        lanBrowser.start(preferredURL: store.serverURL)
                    } label: {
                        Label("重新掃描", systemImage: "arrow.clockwise")
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.mini)
                }

                if lanBrowser.hosts.isEmpty {
                    HStack(spacing: 8) {
                        if lanBrowser.isSearching {
                            ProgressView().controlSize(.small)
                        }
                        Text(lanBrowser.isSearching ? "正在掃描區網 NB55 主機…" : "尚未偵測到主機，請確認與 NB55 同 Wi-Fi 或下方手動輸入 IP")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)
                } else {
                    ForEach(lanBrowser.hosts) { host in
                        Button {
                            store.serverURL = host.baseURLString
                            Task { await store.connect() }
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(host.name)
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(.primary)
                                    Text(host.baseURLString)
                                        .font(.caption.monospaced())
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.secondary)
                            }
                            .padding(10)
                            .background(Color(.secondarySystemGroupedBackground))
                            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(16)
            .background(Color(.systemBackground))
            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        }
    }

    private var discoveredHostsCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label("自動偵測現場 NB55 主機", systemImage: "bonjour")
                    .font(.subheadline.weight(.bold))
                Spacer()
                Button {
                    store.lanBrowser.start(preferredURL: store.serverURL)
                } label: {
                    Label("重新掃描", systemImage: "arrow.clockwise")
                        .font(.caption)
                }
                .buttonStyle(.bordered)
                .controlSize(.small)
            }

            if store.lanBrowser.hosts.isEmpty {
                HStack(spacing: 8) {
                    if store.lanBrowser.isSearching {
                        ProgressView()
                            .controlSize(.small)
                    }
                    Text("搜尋同 Wi-Fi 下的 NB55 網頁主機中…（亦可直接於下方手動輸入 IP）")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .padding(.vertical, 4)
            } else {
                ForEach(store.lanBrowser.hosts) { host in
                    Button {
                        store.serverURL = host.urlString
                        store.startConnect()
                    } label: {
                        HStack {
                            Image(systemName: host.isTLS ? "lock.fill" : "network")
                                .foregroundStyle(Color.accentColor)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(host.name)
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.primary)
                                Text(host.urlString + (host.version.isEmpty ? "" : " · v\(host.version)"))
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text("連線")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color.accentColor)
                        }
                        .padding(10)
                        .background(Color(.secondarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    .buttonStyle(.plain)
                    .disabled(store.isConnecting)
                }
            }
        }
        .padding(16)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .shadow(color: .black.opacity(0.05), radius: 8, y: 2)
    }

    // MARK: - Step 1: Connect to NB55

    private var connectCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("手動連線至 NB55 主機")
                .font(.headline)

            VStack(alignment: .leading, spacing: 6) {
                Text("NB55 HTTPS 網址（僅填 IP 會自動補上 :8081）")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("https://192.168.1.100:8081", text: $store.serverURL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)
                    .padding(12)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
            }

            VStack(alignment: .leading, spacing: 6) {
                Text("本機收銀台名稱")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("例如：iPhone-A台", text: $store.terminalName)
                    .padding(12)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
            }

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text("TLS SHA-256 指紋（選填，首次連線可自動核對）")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    Spacer()
                    if !store.pinnedFingerprint.isEmpty {
                        Button("清除") {
                            store.pinnedFingerprint = ""
                        }
                        .font(.caption)
                    }
                }
                TextField("AA:BB:CC:...（留空將於連線時核對）", text: $store.pinnedFingerprint)
                    .font(.system(.caption, design: .monospaced))
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .padding(12)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
            }

            if store.isConnecting {
                HStack(spacing: 10) {
                    Button {
                        store.cancelConnect()
                    } label: {
                        HStack {
                            ProgressView()
                            Text("連線中…點此取消")
                                .font(.headline)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                    }
                    .buttonStyle(.bordered)
                    .tint(.red)
                }
            } else {
                Button {
                    store.startConnect()
                } label: {
                    Text("連線至 NB55")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.borderedProminent)
                .disabled(store.serverURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .padding(20)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .shadow(color: .black.opacity(0.05), radius: 8, y: 2)
    }

    // MARK: - Step 2: PIN Entry

    private var pinCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("輸入網頁存取碼")
                .font(.headline)
            Text("此 NB55 主機已啟用存取碼保護，請輸入攤位存取碼（支援英數）。")
                .font(.subheadline)
                .foregroundStyle(.secondary)

            SecureField("請輸入存取碼", text: $pinInput)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .padding(12)
                .background(Color(.secondarySystemBackground))
                .clipShape(RoundedRectangle(cornerRadius: 10))
                .onSubmit {
                    Task { await store.submitPin(pinInput) }
                }

            Button {
                Task { await store.submitPin(pinInput) }
            } label: {
                HStack {
                    if store.isConnecting {
                        ProgressView().tint(.white)
                    }
                    Text("驗證存取碼")
                        .font(.headline)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
            }
            .buttonStyle(.borderedProminent)
            .disabled(store.isConnecting || pinInput.isEmpty)

            Button("返回修改主機網址", role: .cancel) {
                pinInput = ""
                store.cancelLoginAndDisconnect()
            }
            .frame(maxWidth: .infinity)
        }
        .padding(20)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .shadow(color: .black.opacity(0.05), radius: 8, y: 2)
    }

    // MARK: - Step 3: NB55 Approval Code

    private func approvalCard(code: String, clientIp: String) -> some View {
        VStack(spacing: 18) {
            Text("等待 NB55 實體機核准")
                .font(.headline)

            Text("請持授權工作人員卡於 NB55 核對以下 4 位數驗證碼並點選「核准登入」：")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)

            Text(code)
                .font(.system(size: 40, weight: .bold, design: .monospaced))
                .tracking(6)
                .foregroundStyle(Color.accentColor)
                .padding(.vertical, 14)
                .padding(.horizontal, 24)
                .background(Color.accentColor.opacity(0.1))
                .clipShape(RoundedRectangle(cornerRadius: 14))

            if !clientIp.isEmpty {
                Text("本機來源 IP：\(clientIp)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            HStack(spacing: 8) {
                ProgressView()
                Text("自動輪詢核准狀態中…")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

            HStack(spacing: 12) {
                Button("重新產生驗證碼") {
                    Task { await store.beginWebLoginRequest() }
                }
                .buttonStyle(.bordered)

                Button("取消", role: .destructive) {
                    store.cancelLoginAndDisconnect()
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .shadow(color: .black.opacity(0.05), radius: 8, y: 2)
    }
}
