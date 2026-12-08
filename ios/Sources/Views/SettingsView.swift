import SwiftUI

// MARK: - Admin settings draft

/// One editable host setting: what the admin is typing (`value`) and the host's current value (`base`).
/// Untouched fields follow the host; a field edited here keeps the edit and is flagged when the host value
/// changes underneath it (another admin saved), so a save never silently overwrites that change.
struct DraftSlot<T: Equatable>: Equatable {
    var value: T
    var base: T
    var hostChanged = false
    var dirty: Bool { value != base }
    var conflict: Bool { dirty && hostChanged }
}

/// Drafts of the admin cards (2, 4–7). Saved together with one POST /api/settings, which overwrites every field,
/// so saving is only possible once a complete host snapshot has been loaded.
@MainActor
final class AdminSettingsDraft: ObservableObject {
    @Published var prefix = DraftSlot(value: "", base: "")
    @Published var nb55Terminal = DraftSlot(value: "", base: "")
    @Published var footer = DraftSlot(value: "", base: "")
    @Published var shifts = DraftSlot(value: "", base: "")
    @Published var coupons = DraftSlot(value: "", base: "")
    @Published var catalog = DraftSlot(value: "", base: "")
    @Published var staff = DraftSlot(value: "", base: "")
    @Published var stub = DraftSlot(value: false, base: false)
    @Published var watermark = DraftSlot(value: false, base: false)
    /// A complete snapshot (catalog, coupons, staff present) has been loaded from the host.
    @Published private(set) var loaded = false

    private var lastRev: Int64?

    var dirtyCount: Int {
        [prefix.dirty, nb55Terminal.dirty, footer.dirty, shifts.dirty, coupons.dirty, catalog.dirty, staff.dirty,
         stub.dirty, watermark.dirty].filter { $0 }.count
    }

    var conflictCount: Int {
        [prefix.conflict, nb55Terminal.conflict, footer.conflict, shifts.conflict, coupons.conflict, catalog.conflict,
         staff.conflict, stub.conflict, watermark.conflict].filter { $0 }.count
    }

    /// `adopt`: take every host value (after our own save, or when discarding).
    func sync(from info: POSInfo?, adopt: Bool = false) {
        guard let info, let catalogRaw = info.catalogRaw, let couponsRaw = info.couponsRaw,
              let staffRaw = info.staffRaw else { return }
        if !adopt, loaded, info.rev != nil, info.rev == lastRev { return }
        let take = adopt || !loaded
        Self.merge(&prefix, info.prefix ?? "S27", take)
        Self.merge(&nb55Terminal, info.nb55Terminal ?? "NB55-主機", take)
        Self.merge(&footer, info.footer ?? "", take)
        Self.merge(&shifts, info.shiftsRaw ?? (info.shifts?.joined(separator: "\n") ?? ""), take)
        Self.merge(&coupons, couponsRaw, take)
        Self.merge(&catalog, catalogRaw, take)
        Self.merge(&staff, staffRaw, take)
        Self.merge(&stub, info.stub ?? false, take)
        Self.merge(&watermark, info.testWatermark ?? false, take)
        lastRev = info.rev
        loaded = true
    }

    private static func merge<T: Equatable>(_ s: inout DraftSlot<T>, _ host: T, _ take: Bool) {
        if take || !s.dirty {
            s = DraftSlot(value: host, base: host)
        } else if host != s.base {
            s.base = host
            s.hostChanged = s.dirty      // someone else changed it; only a conflict if ours still differs
        }
    }

    func discardAll() {
        prefix.value = prefix.base; nb55Terminal.value = nb55Terminal.base; footer.value = footer.base
        shifts.value = shifts.base; coupons.value = coupons.base; catalog.value = catalog.base
        staff.value = staff.base; stub.value = stub.base; watermark.value = watermark.base
        clearHostFlags()
    }

    private func clearHostFlags() {
        prefix.hostChanged = false; nb55Terminal.hostChanged = false; footer.hostChanged = false
        shifts.hostChanged = false; coupons.hostChanged = false; catalog.hostChanged = false
        staff.hostChanged = false; stub.hostChanged = false; watermark.hostChanged = false
    }

    func payload() -> AdminSettingsPayload {
        AdminSettingsPayload(
            prefix: prefix.value.trimmingCharacters(in: .whitespacesAndNewlines),
            nb55Terminal: nb55Terminal.value.trimmingCharacters(in: .whitespacesAndNewlines),
            footer: footer.value,
            shiftsRaw: shifts.value,
            coupons: coupons.value,
            catalog: catalog.value,
            staffRaw: staff.value,
            stub: stub.value,
            testWatermark: watermark.value
        )
    }
}

// MARK: - Settings tab

struct SettingsView: View {
    @EnvironmentObject private var store: POSStore
    @StateObject private var draft = AdminSettingsDraft()

    @State private var editingTerminal = ""
    @State private var terminalError: String?
    @State private var showLogoutConfirm = false
    @State private var showClearPinConfirm = false
    @State private var showDiscardConfirm = false
    @State private var showRestockSheet = false
    @State private var showAuditsSheet = false
    @State private var exportURL: URL?
    @State private var isSavingAdmin = false
    @State private var pendingDensity: Int?
    @State private var pendingBeep: Bool?

    private let densityLabels = [(1, "極淡"), (2, "偏淡"), (3, "標準"), (4, "偏濃"), (5, "極濃")]

    var body: some View {
        NavigationStack {
            List {
                // 1. 本機出單機與印表機（對齊 Pixel 10 #1）
                printerSection
                if store.isAdmin {
                    // 2. 收據選項（對齊 Pixel 10 #2，管理員）
                    receiptOptionsSection
                }
                // 3. 收銀端與主機連線（對齊 Pixel 10 #3）
                connectionSection
                if store.isAdmin {
                    // 4. 基本設定 / 5. 折扣碼 / 6. 商品目錄與庫存 / 7. 授權人員（對齊 Pixel 10 #4–#7）
                    basicSettingsSection
                    hostListsSection
                    // 8. 備份與稽核（對齊 Pixel 10 #8）
                    backupAuditSection
                }
                accountSection
            }
            .listStyle(.insetGrouped)
            .scrollDismissesKeyboard(.interactively)
            .toolbar(.hidden, for: .navigationBar)
            .safeAreaInset(edge: .bottom) { saveBar }
        }
        .onAppear {
            editingTerminal = store.terminalName
            terminalError = nil
            draft.sync(from: store.info)
        }
        .onChange(of: store.info?.rev) { _ in
            draft.sync(from: store.info)
        }
        .alert("確定要登出嗎？", isPresented: $showLogoutConfirm) {
            Button("登出 / 切換人員", role: .destructive) {
                Task { await store.logout() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text(draft.dirtyCount > 0
                 ? "尚有 \(draft.dirtyCount) 項設定未儲存，登出後會遺失。登出後需重新於 NB55 核准登入，不影響已結帳訂單或現行班別。"
                 : "登出後需重新於 NB55 核准登入，不會影響已結帳訂單或現行班別。")
        }
        .alert("清除 HTTPS 憑證綁定？", isPresented: $showClearPinConfirm) {
            Button("清除綁定", role: .destructive) { store.clearPinnedFingerprint() }
            Button("取消", role: .cancel) {}
        } message: {
            Text("下次連線會重新顯示主機憑證指紋，請與 NB55 畫面上的指紋核對後再信任。")
        }
        .confirmationDialog("捨棄 \(draft.dirtyCount) 項未儲存的變更？", isPresented: $showDiscardConfirm, titleVisibility: .visible) {
            Button("捨棄變更", role: .destructive) { draft.discardAll() }
            Button("繼續編輯", role: .cancel) {}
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
        let p = store.info?.printer
        let connected = p?.connected ?? false
        return Section {
            Picker("本機指定出單機", selection: $store.printerTarget) {
                ForEach(store.availablePrinterTargets) { opt in
                    Text(opt.label).tag(opt.id)
                }
            }

            // 標題在上、狀態在下：狀態文字很長（「NB55 內建已就緒 · 藍牙 InnerPrinter（待命）」），
            // 放進 LabeledContent 的右欄會被擠成窄欄，iOS 26 上算出很高的列卻只畫出第一行。
            VStack(alignment: .leading, spacing: 4) {
                Text("主機出單機")
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Image(systemName: connected ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                    Text(p?.status ?? (connected ? "就緒" : "未連線"))
                        .fixedSize(horizontal: false, vertical: true)
                }
                .font(.caption.weight(.semibold))
                .foregroundStyle(connected ? .green : .orange)
            }
            if let summary = p?.routingSummary, !summary.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    Text("主機預設出紙")
                    Text(summary)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            if store.isAdmin {
                densityPicker(current: p?.density ?? 3)
                Toggle(isOn: Binding(
                    get: { pendingBeep ?? p?.b1Beep ?? false },
                    set: { on in
                        pendingBeep = on
                        Task {
                            await store.updatePrinterB1Beep(on)
                            pendingBeep = nil
                        }
                    }
                )) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("B1 出單提示音")
                        Text("B1 收到整張收據時嗶一聲（需新版 B1 receipt 韌體）")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .disabled(store.isOffline || p?.b1Beep == nil || pendingBeep != nil)
            } else if let densityLabel = p?.densityLabel, !densityLabel.isEmpty {
                LabeledContent("列印濃度") {
                    Text(densityLabel).font(.caption).foregroundStyle(.secondary)
                }
            }

            Button {
                Task { await store.runTestPrint() }
            } label: {
                Label("列印測試頁", systemImage: "printer")
            }
            .disabled(store.isOffline || store.printerTarget == "none" || store.isPrintBusy)

            if store.printerTarget != "none" && store.printerTarget != "nb55" {
                Button {
                    Task { await store.runTestBeep() }
                } label: {
                    Label("測試 B1 蜂鳴器", systemImage: "speaker.wave.2")
                }
                .disabled(store.isOffline || store.isPrintBusy)
            }
        } header: {
            Text("本機出單機與印表機")
        } footer: {
            if store.usesLocalBle {
                Text("本機 BLE 直連：iPhone 以讀名牌的同一條 BLE 連線讓 B1 出單（需新版 B1 receipt 韌體），這台 B1 不可再被 NB55 或其他裝置以藍牙連線。")
            } else {
                Text("每台收銀機可各自指定出單機，互不干擾。")
            }
        }
    }

    private func densityPicker(current: Int) -> some View {
        let shown = pendingDensity ?? current
        return VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("墨水濃度（1–5 級）")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                if pendingDensity != nil {
                    ProgressView().controlSize(.mini)
                }
            }
            HStack(spacing: 6) {
                ForEach(densityLabels, id: \.0) { val, lbl in
                    let sel = shown == val
                    Button {
                        guard val != current else { return }
                        pendingDensity = val
                        Task {
                            await store.updatePrinterDensity(val)
                            pendingDensity = nil
                        }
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
                    .disabled(store.isOffline || pendingDensity != nil)
                    .accessibilityLabel("濃度 \(val)：\(lbl)")
                    .accessibilityAddTraits(sel ? .isSelected : [])
                }
            }
        }
        .padding(.vertical, 4)
    }

    // MARK: - Card 2: 收據選項

    private var receiptOptionsSection: some View {
        Section {
            Toggle(isOn: $draft.stub.value) {
                DraftLabel(title: "結帳同時印存根聯", dirty: draft.stub.dirty, conflict: draft.stub.conflict)
            }
            Toggle(isOn: $draft.watermark.value) {
                DraftLabel(title: "列印「測試」浮水印", dirty: draft.watermark.dirty, conflict: draft.watermark.conflict)
            }
            VStack(alignment: .leading, spacing: 4) {
                DraftLabel(title: "收據頁尾文字", dirty: draft.footer.dirty, conflict: draft.footer.conflict, caption: true)
                TextField("感謝支持 SITCON 2027！", text: $draft.footer.value, axis: .vertical)
                    .lineLimit(1...4)
            }
        } header: {
            Text("收據選項")
        }
        .disabled(!draft.loaded)
    }

    // MARK: - Card 3: 收銀端與主機連線

    private var connectionSection: some View {
        let trimmedTerminal = editingTerminal.trimmingCharacters(in: .whitespacesAndNewlines)
        return Section("收銀端與主機連線") {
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

            VStack(alignment: .leading, spacing: 4) {
                Text("本機收銀台名稱")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                HStack {
                    TextField("如 iPhone-A台", text: $editingTerminal)
                        .submitLabel(.done)
                        .onSubmit { saveTerminal() }
                        .onChange(of: editingTerminal) { _ in terminalError = nil }
                    Button("儲存") { saveTerminal() }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.small)
                        .disabled(trimmedTerminal.isEmpty || trimmedTerminal == store.terminalName)
                }
                if let err = terminalError {
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(.red)
                }
            }

            Toggle("收銀時保持螢幕常亮", isOn: $store.keepScreenAwake)

            LabeledContent("主機網址") {
                Text(store.serverURL)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .textSelection(.enabled)
            }
            LabeledContent("伺服器版本") {
                Text("v\(store.info?.appVersion ?? "—")")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            LabeledContent("CoreNFC 名牌感應") {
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
                        Button("清除綁定", role: .destructive) { showClearPinConfirm = true }
                            .font(.caption)
                            .buttonStyle(.borderless)
                    }
                    Text(Self.formattedFingerprint(store.pinnedFingerprint))
                        .font(.system(size: 10.5, design: .monospaced))
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
            }

            Button {
                Task {
                    await store.reconnectNow(silent: false)
                    draft.sync(from: store.info)   // keeps unsaved edits; untouched fields follow the host
                }
            } label: {
                Label("立即重連並同步主機", systemImage: "arrow.triangle.2.circlepath")
            }
        }
    }

    private func saveTerminal() {
        terminalError = store.validateAndSaveTerminalName(editingTerminal)
        if terminalError == nil { editingTerminal = store.terminalName }
    }

    private static func formattedFingerprint(_ fp: String) -> String {
        let parts = fp.split(separator: ":")
        guard parts.count == 32 else { return fp }
        return parts[0..<16].joined(separator: ":") + "\n" + parts[16..<32].joined(separator: ":")
    }

    // MARK: - Card 4: 基本設定

    private var basicSettingsSection: some View {
        Section("基本設定") {
            if !draft.loaded {
                Label("正在從主機載入設定…（載入完成前無法編輯或儲存）", systemImage: "hourglass")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            VStack(alignment: .leading, spacing: 4) {
                DraftLabel(title: "單號前綴", dirty: draft.prefix.dirty, conflict: draft.prefix.conflict, caption: true)
                TextField("S27", text: $draft.prefix.value)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
            }
            VStack(alignment: .leading, spacing: 4) {
                DraftLabel(title: "NB55 主機收銀台名稱", dirty: draft.nb55Terminal.dirty, conflict: draft.nb55Terminal.conflict, caption: true)
                TextField("NB55-主機", text: $draft.nb55Terminal.value)
                    .autocorrectionDisabled()
            }
            NavigationLink {
                RawSettingEditor(title: "班別清單", slot: $draft.shifts,
                                 help: "每行一個班別，例如：\n班A\n班B")
            } label: {
                RawSettingRow(title: "班別清單", summary: SettingsSummary.shifts(draft.shifts.value), slot: draft.shifts)
            }
        }
        .disabled(!draft.loaded)
    }

    // MARK: - Cards 5–7: 折扣碼、商品目錄與庫存、授權人員

    private var hostListsSection: some View {
        Section {
            NavigationLink {
                RawSettingEditor(title: "折扣碼", slot: $draft.coupons,
                                 help: "每行一組：折扣碼,折抵值[,說明[,上限]]\n例如 SITCON42,42,大會折抵 或 VIP10,10%,VIP優惠,50")
            } label: {
                RawSettingRow(title: "折扣碼", summary: SettingsSummary.coupons(draft.coupons.value), slot: draft.coupons)
            }
            NavigationLink {
                RawSettingEditor(title: "商品目錄", slot: $draft.catalog,
                                 help: "[分類] 一行，其下每行：品名,單價[,庫存[,每人限領[,SKU]]]\n固定 SKU 可防止改名錯帳。")
            } label: {
                RawSettingRow(title: "商品目錄", summary: SettingsSummary.catalog(draft.catalog.value), slot: draft.catalog)
            }
            Button {
                showRestockSheet = true
            } label: {
                Label("快速補貨 / 調整庫存", systemImage: "shippingbox.fill")
            }
            .disabled(store.isOffline)
            NavigationLink {
                RawSettingEditor(title: "授權人員", slot: $draft.staff, uppercase: true,
                                 help: "每行一個工號。已綁卡後僅限名單內卡片登入；留空則不限制。")
            } label: {
                RawSettingRow(title: "授權人員", summary: SettingsSummary.staff(draft.staff.value), slot: draft.staff)
            }
            Button {
                Task {
                    exportURL = await store.exportTempFile(path: "/api/export/staff.csv", filename: "SITCON2027_staff.csv")
                }
            } label: {
                Label("匯出人員 CSV", systemImage: "person.2.badge.gearshape")
            }
            .disabled(store.isOffline)
        } header: {
            Text("折扣碼、商品與人員")
        }
        .disabled(!draft.loaded)
    }

    // MARK: - Card 8: 備份與稽核

    private var backupAuditSection: some View {
        Section("備份與稽核") {
            Button {
                Task {
                    let df = DateFormatter()
                    df.locale = Locale(identifier: "en_US_POSIX")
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

    private var accountSection: some View {
        Section {
            Button(role: .destructive) {
                showLogoutConfirm = true
            } label: {
                Label("登出 / 切換人員", systemImage: "rectangle.portrait.and.arrow.right")
            }
        }
    }

    // MARK: - Save bar (admin drafts)

    @ViewBuilder
    private var saveBar: some View {
        if store.isAdmin && (draft.dirtyCount > 0 || isSavingAdmin) {
            VStack(spacing: 0) {
                Divider()
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("\(draft.dirtyCount) 項設定尚未儲存")
                            .font(.subheadline.weight(.semibold))
                        if draft.conflictCount > 0 {
                            Text("其中 \(draft.conflictCount) 項已被其他人在主機修改，儲存會覆蓋")
                                .font(.caption)
                                .foregroundStyle(.orange)
                        } else if store.isOffline {
                            Text("已斷線，恢復連線後才能儲存")
                                .font(.caption)
                                .foregroundStyle(.red)
                        }
                    }
                    Spacer()
                    Button("捨棄") { showDiscardConfirm = true }
                        .disabled(isSavingAdmin)
                    Button {
                        Task { await saveAllAdminSettings() }
                    } label: {
                        if isSavingAdmin {
                            ProgressView()
                        } else {
                            Text("儲存").bold()
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(isSavingAdmin || store.isOffline || !draft.loaded)
                }
                .padding(.horizontal)
                .padding(.vertical, 10)
            }
            .background(.bar)
        }
    }

    private func saveAllAdminSettings() async {
        guard draft.loaded else { return }
        isSavingAdmin = true
        defer { isSavingAdmin = false }
        if await store.saveAdminSettings(draft.payload()) {
            draft.sync(from: store.info, adopt: true)   // host may normalise what we sent
        }
    }
}

// MARK: - Draft helpers

/// Field title with an "edited" / "changed on host" marker.
private struct DraftLabel: View {
    let title: String
    let dirty: Bool
    let conflict: Bool
    var caption = false

    var body: some View {
        HStack(spacing: 6) {
            if caption {
                Text(title).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
            } else {
                Text(title)
            }
            if conflict {
                Label("主機已被修改", systemImage: "exclamationmark.triangle.fill")
                    .labelStyle(.titleAndIcon)
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.orange)
            } else if dirty {
                Text("已修改")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(Color.accentColor)
            }
        }
    }
}

private struct RawSettingRow: View {
    let title: String
    let summary: String
    let slot: DraftSlot<String>

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            DraftLabel(title: title, dirty: slot.dirty, conflict: slot.conflict)
            Text(summary)
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(1)
        }
        .padding(.vertical, 2)
    }
}

/// Full-screen editor for a multi-line host setting (catalog, coupons, staff, shifts).
private struct RawSettingEditor: View {
    let title: String
    @Binding var slot: DraftSlot<String>
    var uppercase = false
    let help: String
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if slot.conflict {
                Label("你編輯期間，主機上的「\(title)」已被其他人修改；儲存會以你的內容覆蓋。可先「還原」查看主機版本。",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.caption)
                    .foregroundStyle(.orange)
                    .padding(.horizontal)
                    .padding(.vertical, 8)
            }
            TextEditor(text: $slot.value)
                .font(.system(.footnote, design: .monospaced))
                .textInputAutocapitalization(uppercase ? .characters : .never)
                .autocorrectionDisabled()
                .focused($focused)
                .padding(.horizontal, 12)
            Divider()
            Text(help)
                .font(.caption)
                .foregroundStyle(.secondary)
                .padding(.horizontal)
                .padding(.vertical, 8)
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("還原") {
                    slot.value = slot.base
                    slot.hostChanged = false
                }
                .disabled(!slot.dirty)
            }
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("完成") { focused = false }
            }
        }
    }
}

enum SettingsSummary {
    private static func lines(_ s: String) -> [String] {
        s.split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && !$0.hasPrefix("#") }
    }

    static func shifts(_ s: String) -> String {
        let l = lines(s)
        return l.isEmpty ? "未設定" : "\(l.count) 個：" + l.joined(separator: "、")
    }

    static func coupons(_ s: String) -> String {
        let l = lines(s)
        return l.isEmpty ? "未設定折扣碼" : "\(l.count) 組：" + l.map { $0.split(separator: ",").first.map(String.init) ?? $0 }.joined(separator: "、")
    }

    static func catalog(_ s: String) -> String {
        let l = lines(s)
        let cats = l.filter { $0.hasPrefix("[") }.count
        let items = l.count - cats
        return items == 0 ? "尚無商品" : "\(items) 項商品" + (cats > 0 ? " · \(cats) 個分類" : "")
    }

    static func staff(_ s: String) -> String {
        let l = lines(s)
        return l.isEmpty ? "未限制（任何已綁卡人員皆可登入）" : "\(l.count) 人"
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
    @State private var isRestocking = false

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
                                    guard !isRestocking else { return }
                                    isRestocking = true
                                    Task {
                                        await store.restock(cat: item.cat, name: item.name, delta: 10)
                                        isRestocking = false
                                    }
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
                                .disabled(isRestocking)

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
