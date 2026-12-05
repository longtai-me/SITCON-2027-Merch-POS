import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var store: POSStore

    @State private var editingTerminal = ""
    @State private var terminalError: String?
    @State private var showLogoutConfirm = false
    @State private var showRestockSheet = false

    var body: some View {
        NavigationStack {
            List {
                // Staff Identity Section
                Section("登入身分") {
                    HStack {
                        Image(systemName: store.isAdmin ? "person.badge.shield.checkmark.fill" : "person.fill")
                            .font(.title2)
                            .foregroundStyle(store.isAdmin ? Color.accentColor : Color.secondary)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(store.currentStaff.name.isEmpty ? "工作人員" : store.currentStaff.name)
                                .font(.headline)
                            Text("\(store.isAdmin ? "管理員" : "收銀員") · 目前班別：\(store.currentShift)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                    }
                    .padding(.vertical, 4)

                    Button(role: .destructive) {
                        showLogoutConfirm = true
                    } label: {
                        Label("登出 / 切換人員", systemImage: "rectangle.portrait.and.arrow.right")
                    }
                }

                // Terminal Name Section
                Section("本機收銀台名稱") {
                    HStack {
                        TextField("例如：iPhone-A台", text: $editingTerminal)
                        Button("儲存") {
                            terminalError = store.validateAndSaveTerminalName(editingTerminal)
                        }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.small)
                    }
                    if let err = terminalError {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }
                }

                // Printer Status Section
                Section {
                    Picker("本機指定出單機", selection: $store.printerTarget) {
                        ForEach(store.availablePrinterTargets) { opt in
                            Text(opt.label).tag(opt.id)
                        }
                    }

                    let p = store.info?.printer
                    HStack {
                        Text("主機連線狀態")
                        Spacer()
                        Label(
                            (p?.connected ?? false) ? (p?.status ?? "就緒") : (p?.status ?? "未連線"),
                            systemImage: (p?.connected ?? false) ? "checkmark.circle.fill" : "exclamationmark.triangle.fill"
                        )
                        .font(.caption.weight(.semibold))
                        .foregroundStyle((p?.connected ?? false) ? .green : .orange)
                    }
                    if let summary = p?.routingSummary, !summary.isEmpty {
                        HStack {
                            Text("主機預設出紙")
                            Spacer()
                            Text(summary)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if let densityLabel = p?.densityLabel, !densityLabel.isEmpty {
                        HStack {
                            Text("列印濃度")
                            Spacer()
                            Text(densityLabel)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    Button {
                        Task { await store.runTestPrint() }
                    } label: {
                        Label("列印測試頁", systemImage: "printer")
                    }
                    .disabled(store.isOffline)
                } header: {
                    Text("本機出單機與印表機")
                } footer: {
                    Text("每台收銀機（iPhone／iPad／網頁）皆可獨立指定出單機，例如 A 台印 NB55 內建、B 台印指定藍牙出單機，互不干擾。")
                }

                // Admin Tools
                if store.isAdmin {
                    Section("管理員快捷功能") {
                        Button {
                            showRestockSheet = true
                        } label: {
                            Label("快速補貨 / 調整庫存", systemImage: "shippingbox.fill")
                        }
                        .disabled(store.isOffline)
                    }
                }

                // Connection & TLS Security
                Section("連線與安全資訊") {
                    Toggle("收銀時保持螢幕常亮", isOn: $store.keepScreenAwake)

                    HStack {
                        Text("主機網址")
                        Spacer()
                        Text(store.serverURL)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    HStack {
                        Text("伺服器版本")
                        Spacer()
                        Text("v\(store.info?.appVersion ?? "—")")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("CoreNFC 名牌感應")
                        Spacer()
                        Text(NFCBadgeReader.isAvailable ? "支援" : "不支援（模擬器或無 NFC）")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    if !store.pinnedFingerprint.isEmpty {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text("已綁定 TLS SHA-256 指紋")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Button("清除綁定", role: .destructive) {
                                    store.pinnedFingerprint = ""
                                    store.showToast("已清除綁定指紋，下次連線將重新核對")
                                }
                                .font(.caption)
                            }
                            Text(store.pinnedFingerprint)
                                .font(.system(.caption2, design: .monospaced))
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                        }
                    }

                    Button {
                        Task { await store.reconnectNow(silent: false) }
                    } label: {
                        Label("立即重連並同步主機", systemImage: "arrow.triangle.2.circlepath")
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("設定")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear {
                editingTerminal = store.terminalName
                terminalError = nil
            }
            .alert("確定要登出嗎？", isPresented: $showLogoutConfirm) {
                Button("登出 / 切換人員", role: .destructive) {
                    Task { await store.logout() }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("登出後需重新於 NB55 核准登入，不會影響已結帳訂單或現行班別。")
            }
            .sheet(isPresented: $showRestockSheet) {
                QuickRestockSheet()
                    .environmentObject(store)
                    .toastOverlay(store: store)
            }
        }
    }
}

struct QuickRestockSheet: View {
    @EnvironmentObject private var store: POSStore
    @Environment(\.dismiss) private var dismiss

    @State private var selectedItem: CatalogItem?
    @State private var deltaText = "10"

    private var limitedItems: [CatalogItem] {
        store.categories.flatMap { $0.items }.filter { $0.stockLimit >= 0 }
    }

    var body: some View {
        NavigationStack {
            List {
                if limitedItems.isEmpty {
                    Text("目前商品目錄中沒有設定限量庫存的商品")
                        .foregroundStyle(.secondary)
                } else {
                    Section("點選商品調整庫存") {
                        ForEach(limitedItems) { item in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(item.name)
                                        .font(.subheadline.weight(.medium))
                                    Text("\(item.cat) · 上限 \(item.stockLimit) · 剩餘 \(item.remaining)")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button("+10") {
                                    Task { await store.restock(cat: item.cat, name: item.name, delta: 10) }
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.small)

                                Button("自訂") {
                                    selectedItem = item
                                    deltaText = "10"
                                }
                                .buttonStyle(.borderedProminent)
                                .controlSize(.small)
                            }
                        }
                    }
                }
            }
            .navigationTitle("快速補貨")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .alert("調整庫存：\(selectedItem?.name ?? "")", isPresented: Binding(
                get: { selectedItem != nil },
                set: { if !$0 { selectedItem = nil } }
            )) {
                TextField("輸入增減數量（例如 20 或 -5）", text: $deltaText)
                    .keyboardType(.numbersAndPunctuation)
                Button("確認更新") {
                    if let item = selectedItem, let d = Int(deltaText.trimmingCharacters(in: .whitespacesAndNewlines)), d != 0 {
                        Task { await store.restock(cat: item.cat, name: item.name, delta: d) }
                    }
                    selectedItem = nil
                }
                Button("取消", role: .cancel) { selectedItem = nil }
            } message: {
                Text("正數為補貨增加庫存上限，負數為扣減庫存上限。")
            }
        }
    }
}
