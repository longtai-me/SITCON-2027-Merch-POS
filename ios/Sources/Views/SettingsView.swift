import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var store: POSStore

    @State private var editingTerminal = ""
    @State private var terminalError: String?
    @State private var showLogoutConfirm = false
    @State private var showRestockSheet = false
    @State private var showAuditsSheet = false
    @State private var exportURL: URL?

    // Admin form fields (aligned with Pixel 10 & NB55 8-card order)
    @State private var draftPrefix = ""
    @State private var draftNb55Term = ""
    @State private var draftFooter = ""
    @State private var draftShifts = ""
    @State private var draftCoupons = ""
    @State private var draftCatalog = ""
    @State private var draftStaff = ""
    @State private var draftStub = false
    @State private var draftWatermark = false
    @State private var isSavingAdmin = false
    @State private var syncedCatalogBase = ""
    @State private var syncedCouponsBase = ""
    @State private var syncedPrefixBase = ""
    @State private var syncedNb55TermBase = ""
    @State private var syncedFooterBase = ""
    @State private var syncedShiftsBase = ""
    @State private var syncedStaffBase = ""
    @State private var initializedDrafts = false

    private let densityLabels = [
        (1, "極淡"),
        (2, "偏淡"),
        (3, "標準"),
        (4, "偏濃"),
        (5, "極濃")
    ]

    var body: some View {
        List {
            // 1. 本機出單機與印表機（對齊 Pixel 10 #1）
            printerSection

            // 2. 收據選項（對齊 Pixel 10 #2，管理員）
            if store.isAdmin {
                receiptOptionsSection
            }

            // 3. 收銀端與主機連線（對齊 Pixel 10 #3）
            connectionSection

            if store.isAdmin {
                // 4. 基本設定（對齊 Pixel 10 #4）
                basicSettingsSection

                // 5. 折扣碼（對齊 Pixel 10 #5）
                couponsSection

                // 6. 商品目錄與庫存（對齊 Pixel 10 #6）
                catalogSection

                // 7. 授權人員（對齊 Pixel 10 #7）
                staffSection

                // 8. 備份與稽核（對齊 Pixel 10 #8）
                backupAuditSection

                // 底部「儲存設定」主按鈕（對齊 Pixel 10 & NB55）
                Section {
                    Button {
                        Task { await saveAllAdminSettings() }
                    } label: {
                        HStack {
                            Spacer()
                            if isSavingAdmin {
                                ProgressView()
                            } else {
                                Text("儲存設定")
                                    .font(.headline)
                            }
                            Spacer()
                        }
                    }
                    .disabled(isSavingAdmin || store.isOffline)
                }
            }
        }
        .listStyle(.insetGrouped)
        .onAppear {
            editingTerminal = store.terminalName
            terminalError = nil
            if !initializedDrafts {
                syncDraftsFromInfo(force: true)
                initializedDrafts = true
            } else {
                syncDraftsFromInfo(force: false)
            }
        }
        .onChange(of: store.info?.rev) { _ in
            syncDraftsFromInfo(force: false)
        }
        .onChange(of: showRestockSheet) { showing in
            if !showing {
                syncDraftsFromInfo(force: false)
            }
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
        .sheet(isPresented: $showAuditsSheet) {
            AuditsLogSheet()
                .environmentObject(store)
                .toastOverlay(store: store)
        }
        .sheet(isPresented: Binding(
            get: { exportURL != nil },
            set: { if !$0 { exportURL = nil } }
        )) {
            if let url = exportURL {
                ShareSheet(items: [url])
            }
        }
    }

    // MARK: - Card 1: 本機出單機與印表機

    private var printerSection: some View {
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

            if store.isAdmin {
                let curDensity = p?.density ?? 3
                VStack(alignment: .leading, spacing: 8) {
                    Text("墨水濃度（1–5 級）")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    HStack(spacing: 6) {
                        ForEach(densityLabels, id: \.0) { val, lbl in
                            let sel = (curDensity == val)
                            Button {
                                Task { await store.updatePrinterDensity(val) }
                            } label: {
                                Text(lbl)
                                    .font(.caption.weight(sel ? .bold : .medium))
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 7)
                                    .background(sel ? Color.accentColor : Color(.secondarySystemBackground))
                                    .foregroundStyle(sel ? .white : .primary)
                                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                            }
                            .buttonStyle(.plain)
                            .disabled(store.isOffline)
                        }
                    }
                }
                .padding(.vertical, 4)

                Toggle(isOn: Binding(
                    get: { p?.b1Beep ?? false },
                    set: { on in Task { await store.updatePrinterB1Beep(on) } }
                )) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("B1 出單提示音")
                        Text("B1 收到整張收據時嗶一聲，需新版 B1 receipt 韌體")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .disabled(store.isOffline || p?.b1Beep == nil)
            } else if let densityLabel = p?.densityLabel, !densityLabel.isEmpty {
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

            Button {
                Task { await store.runTestBeep() }
            } label: {
                Label("測試 B1 蜂鳴器", systemImage: "speaker.wave.2")
            }
            .disabled(store.isOffline || store.printerTarget == "none")
        } header: {
            Text("本機出單機與印表機")
        } footer: {
            Text("每台收銀機皆可獨立指定出單機（NB55 內建／藍牙出單機／不出單），互不干擾。選「本機 BLE 直連」時，iPhone 以讀名牌的同一條 BLE 連線直接讓 B1 出單（需支援 BLE 出單的新版 B1 receipt 韌體）；此時該台 B1 不可再被 NB55 或其他裝置以藍牙連線。")
        }
    }

    // MARK: - Card 2: 收據選項

    private var receiptOptionsSection: some View {
        Section("收據選項") {
            Toggle("結帳同時印存根聯", isOn: $draftStub)
            Toggle("列印「測試」浮水印", isOn: $draftWatermark)
            VStack(alignment: .leading, spacing: 4) {
                Text("收據頁尾文字")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("感謝支持 SITCON 2027！", text: $draftFooter)
            }
        }
    }

    // MARK: - Card 3: 收銀端與主機連線

    private var connectionSection: some View {
        Section("收銀端與主機連線") {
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
            .padding(.vertical, 2)

            HStack {
                TextField("本機收銀台名稱（如 iPhone-A台）", text: $editingTerminal)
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
                        Text("HTTPS 憑證 SHA-256 指紋")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                        Button("清除綁定", role: .destructive) {
                            store.clearPinnedFingerprint()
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
                Task {
                    await store.reconnectNow(silent: false)
                    syncDraftsFromInfo(force: true)
                }
            } label: {
                Label("立即重連並同步主機", systemImage: "arrow.triangle.2.circlepath")
            }

            Button(role: .destructive) {
                showLogoutConfirm = true
            } label: {
                Label("登出 / 切換人員", systemImage: "rectangle.portrait.and.arrow.right")
            }
        }
    }

    // MARK: - Card 4: 基本設定

    private var basicSettingsSection: some View {
        Section("基本設定") {
            VStack(alignment: .leading, spacing: 4) {
                Text("單號前綴")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("S27", text: $draftPrefix)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
            }
            VStack(alignment: .leading, spacing: 4) {
                Text("NB55 主機收銀台名稱")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("NB55-主機", text: $draftNb55Term)
            }
            VStack(alignment: .leading, spacing: 4) {
                Text("班別清單（每行一個）")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextEditor(text: $draftShifts)
                    .font(.system(.footnote, design: .monospaced))
                    .frame(minHeight: 68)
            }
        }
    }

    // MARK: - Card 5: 折扣碼

    private var couponsSection: some View {
        Section {
            TextEditor(text: $draftCoupons)
                .font(.system(.footnote, design: .monospaced))
                .frame(minHeight: 88)
        } header: {
            Text("折扣碼")
        } footer: {
            Text("格式：折扣碼,折抵值[,說明[,上限]]（例如 SITCON42,42,大會折抵 或 VIP10,10%,VIP優惠,50）")
        }
    }

    // MARK: - Card 6: 商品目錄與庫存

    private var catalogSection: some View {
        Section {
            Button {
                showRestockSheet = true
            } label: {
                Label("＋ 快速補貨 / 調整庫存", systemImage: "shippingbox.fill")
            }
            .disabled(store.isOffline)

            TextEditor(text: $draftCatalog)
                .font(.system(.footnote, design: .monospaced))
                .frame(minHeight: 140)
        } header: {
            Text("商品目錄與庫存")
        } footer: {
            Text("[分類] 與 品名,單價[,庫存[,每人限領[,SKU]]]（固定 SKU 可防止改名錯帳）")
        }
    }

    // MARK: - Card 7: 授權人員

    private var staffSection: some View {
        Section {
            TextEditor(text: $draftStaff)
                .font(.system(.footnote, design: .monospaced))
                .textInputAutocapitalization(.characters)
                .autocorrectionDisabled()
                .frame(minHeight: 72)

            Button {
                Task {
                    exportURL = await store.exportTempFile(
                        path: "/api/export/staff.csv",
                        filename: "SITCON2027_staff.csv"
                    )
                }
            } label: {
                Label("匯出人員 CSV", systemImage: "person.2.badge.gearshape")
            }
            .disabled(store.isOffline)
        } header: {
            Text("授權人員")
        } footer: {
            Text("每行一個工號（已綁卡後僅限名單內卡片登入，留空不限制）")
        }
    }

    // MARK: - Card 8: 備份與稽核

    private var backupAuditSection: some View {
        Section("備份與稽核") {
            Button {
                Task {
                    let df = DateFormatter()
                    df.dateFormat = "yyyyMMdd_HHmm"
                    let fn = "SITCON2027_backup_\(df.string(from: Date())).json"
                    exportURL = await store.exportTempFile(path: "/api/backup/export", filename: fn)
                }
            } label: {
                Label("匯出完整備份 JSON", systemImage: "arrow.down.doc.fill")
            }
            .disabled(store.isOffline)

            Button {
                showAuditsSheet = true
            } label: {
                Label("檢視近期稽核紀錄", systemImage: "doc.text.magnifyingglass")
            }
            .disabled(store.isOffline)
        }
    }

    // MARK: - Helpers

    private func syncDraftsFromInfo(force: Bool = false) {
        guard let info = store.info else { return }
        let newPrefix = info.prefix ?? "S27"
        let newNb55 = info.nb55Terminal ?? "NB55-主機"
        let newFooter = info.footer ?? ""
        let newShifts = info.shiftsRaw ?? (info.shifts?.joined(separator: "\n") ?? "")
        let newCoupons = info.couponsRaw ?? ""
        let newCatalog = info.catalogRaw ?? ""
        let newStaff = info.staffRaw ?? ""

        if force || draftPrefix == syncedPrefixBase { draftPrefix = newPrefix }
        if force || draftNb55Term == syncedNb55TermBase { draftNb55Term = newNb55 }
        if force || draftFooter == syncedFooterBase { draftFooter = newFooter }
        if force || draftShifts == syncedShiftsBase { draftShifts = newShifts }
        if force || draftCoupons == syncedCouponsBase { draftCoupons = newCoupons }
        if force || draftCatalog == syncedCatalogBase { draftCatalog = newCatalog }
        if force || draftStaff == syncedStaffBase { draftStaff = newStaff }
        if force {
            draftStub = info.stub ?? false
            draftWatermark = info.testWatermark ?? false
        }

        syncedPrefixBase = newPrefix
        syncedNb55TermBase = newNb55
        syncedFooterBase = newFooter
        syncedShiftsBase = newShifts
        syncedCouponsBase = newCoupons
        syncedCatalogBase = newCatalog
        syncedStaffBase = newStaff
    }

    private func saveAllAdminSettings() async {
        isSavingAdmin = true
        defer { isSavingAdmin = false }
        let payload = AdminSettingsPayload(
            prefix: draftPrefix.trimmingCharacters(in: .whitespacesAndNewlines),
            nb55Terminal: draftNb55Term.trimmingCharacters(in: .whitespacesAndNewlines),
            footer: draftFooter,
            shiftsRaw: draftShifts,
            coupons: draftCoupons,
            catalog: draftCatalog,
            staffRaw: draftStaff,
            stub: draftStub,
            testWatermark: draftWatermark
        )
        let ok = await store.saveAdminSettings(payload)
        if ok {
            syncDraftsFromInfo(force: true)
        }
    }
}

struct AuditsLogSheet: View {
    @EnvironmentObject private var store: POSStore
    @Environment(\.dismiss) private var dismiss
    @State private var audits: [AuditLogEntry] = []
    @State private var isLoading = true

    var body: some View {
        NavigationStack {
            List {
                if isLoading {
                    ProgressView("載入稽核紀錄中…")
                        .frame(maxWidth: .infinity)
                } else if audits.isEmpty {
                    Text("尚無稽核紀錄")
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(audits) { a in
                        VStack(alignment: .leading, spacing: 4) {
                            Text("\(a.timeStr) [\(a.action)] \(a.actor) (\(a.source))")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color.accentColor)
                            if !a.detail.isEmpty {
                                Text(a.detail)
                                    .font(.caption)
                                    .foregroundStyle(.primary)
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
            .navigationTitle("近期稽核紀錄")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .task {
                isLoading = true
                audits = await store.fetchAudits(limit: 120)
                isLoading = false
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
                                Button {
                                    Task { await store.restock(cat: item.cat, name: item.name, delta: 10) }
                                } label: {
                                    Text("+10")
                                        .font(.caption.weight(.semibold))
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(Color.accentColor.opacity(0.14))
                                        .foregroundStyle(Color.accentColor)
                                        .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                }
                                .buttonStyle(.borderless)

                                Button {
                                    selectedItem = item
                                    deltaText = "10"
                                } label: {
                                    Text("自訂")
                                        .font(.caption.weight(.semibold))
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(Color.accentColor)
                                        .foregroundStyle(.white)
                                        .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                }
                                .buttonStyle(.borderless)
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
