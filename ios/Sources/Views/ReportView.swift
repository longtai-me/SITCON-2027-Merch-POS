import SwiftUI

struct ReportView: View {
    @EnvironmentObject private var store: POSStore

    @State private var mode: String = "shift" // "shift" | "all"
    @State private var selectedShift: String = ""
    @State private var selectedTerminal: String = ""
    @State private var cashFloatText: String = ""
    @State private var countedCashText: String = ""
    @State private var isPrinting = false
    @FocusState private var isEditingFloat: Bool

    private var activeShift: String {
        selectedShift.isEmpty ? store.currentShift : selectedShift
    }

    private var cashFloatVal: Int {
        Int(cashFloatText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? (store.report?.cashFloat ?? 0)
    }

    private var countedCashOpt: Int? {
        let t = countedCashText.trimmingCharacters(in: .whitespacesAndNewlines)
        return t.isEmpty ? nil : Int(t)
    }

    var body: some View {
        NavigationStack {
            List {
                // Filter Section
                Section {
                    Picker("報表類型", selection: $mode) {
                        Text("班別結帳報表").tag("shift")
                        Text("全場總報表").tag("all")
                    }
                    .pickerStyle(.segmented)

                    if mode == "shift" {
                        let shifts = store.report?.availableShifts ?? store.info?.availableShifts ?? [store.currentShift]
                        Picker("班別", selection: $selectedShift) {
                            ForEach(shifts.isEmpty ? [store.currentShift] : shifts, id: \.self) { sh in
                                Text(sh).tag(sh)
                            }
                        }
                    }

                    let terminals = store.report?.availableTerminals ?? store.info?.availableTerminals ?? []
                    Picker("收銀台", selection: $selectedTerminal) {
                        Text("全部收銀台").tag("")
                        ForEach(terminals, id: \.self) { t in
                            Text(t).tag(t)
                        }
                    }
                }

                if let rep = store.report {
                    // KPI Summary
                    Section(rep.title) {
                        HStack {
                            kpiCell("有效營收", POSFormat.currency(rep.total), "\(rep.validCount) 筆 · \(rep.totalQty) 件")
                            Divider()
                            kpiCell("現金應收", POSFormat.currency(rep.cashTotal), rep.totalDiscount > 0 ? "折扣 -\(POSFormat.currency(rep.totalDiscount))" : "無折扣")
                        }
                        if rep.voidCount > 0 {
                            HStack {
                                Label("作廢訂單", systemImage: "xmark.circle")
                                    .foregroundStyle(.red)
                                Spacer()
                                Text("\(rep.voidCount) 筆 · \(POSFormat.currency(rep.voidTotal))")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.red)
                            }
                        }
                        if !rep.firstNo.isEmpty {
                            HStack {
                                Text("單號區間")
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Text(rep.firstNo == rep.lastNo ? rep.firstNo : "\(rep.firstNo) ～ \(rep.lastNo)")
                                    .font(.system(.caption, design: .monospaced))
                            }
                        }
                    }

                    // Cash Drawer Reconciliation
                    Section("錢箱現金核對") {
                        HStack {
                            Text("開攤零用金")
                            Spacer()
                            if store.isAdmin {
                                TextField("0", text: $cashFloatText)
                                    .focused($isEditingFloat)
                                    .keyboardType(.numberPad)
                                    .multilineTextAlignment(.trailing)
                                    .frame(width: 100)
                                Button("儲存") {
                                    isEditingFloat = false
                                    Task {
                                        await store.saveCashFloat(max(0, cashFloatVal))
                                        await reloadReport()
                                    }
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                            } else {
                                Text(POSFormat.currency(rep.cashFloat))
                                    .foregroundStyle(.secondary)
                            }
                        }

                        let expectedDrawer = cashFloatVal + rep.cashTotal
                        HStack {
                            Text("錢箱應有現金")
                            Spacer()
                            Text(POSFormat.currency(expectedDrawer))
                                .font(.headline)
                                .foregroundStyle(Color.accentColor)
                        }

                        HStack {
                            Text("實點現金（選填）")
                            Spacer()
                            TextField("輸入點算金額", text: $countedCashText)
                                .keyboardType(.numberPad)
                                .multilineTextAlignment(.trailing)
                                .frame(width: 130)
                        }

                        if let counted = countedCashOpt {
                            let diff = counted - expectedDrawer
                            HStack {
                                Text("現金溢短差")
                                Spacer()
                                Text(diff == 0 ? "相符 ($0)" : (diff > 0 ? "溢收 +\(POSFormat.currency(diff))" : "短少 \(POSFormat.currency(diff))"))
                                    .font(.subheadline.weight(.bold))
                                    .foregroundStyle(diff == 0 ? Color.green : (diff > 0 ? Color.blue : Color.red))
                            }
                        }
                    }

                    // Print Action
                    Section {
                        Button {
                            Task {
                                isPrinting = true
                                await store.printReport(
                                    mode: mode,
                                    shift: activeShift,
                                    terminal: selectedTerminal,
                                    cashFloat: store.isAdmin ? cashFloatVal : nil,
                                    countedCash: countedCashOpt
                                )
                                isPrinting = false
                            }
                        } label: {
                            HStack {
                                Spacer()
                                if isPrinting {
                                    ProgressView()
                                } else {
                                    Label(
                                        store.printerTarget == "none"
                                            ? "此收銀台設為不出單（請於設定選擇出單機）"
                                            : "列印\(mode == "all" ? "全場總報表" : "班別報表")",
                                        systemImage: "printer.fill"
                                    )
                                    .font(.headline)
                                }
                                Spacer()
                            }
                        }
                        .disabled(isPrinting || store.isOffline || store.printerTarget == "none")
                    }

                    // Breakdowns
                    if !rep.byMethod.isEmpty {
                        Section("付款方式統計") {
                            ForEach(rep.byMethod) { row in
                                breakdownRow(title: row.name, count: row.count, total: row.total, cash: nil)
                            }
                        }
                    }

                    if !rep.byCashier.isEmpty {
                        Section("各收銀員統計") {
                            ForEach(rep.byCashier) { row in
                                breakdownRow(title: row.name, count: row.count, total: row.total, cash: row.cash)
                            }
                        }
                    }

                    if !rep.byTerminal.isEmpty {
                        Section("各收銀台統計") {
                            ForEach(rep.byTerminal) { row in
                                breakdownRow(title: row.name, count: row.count, total: row.total, cash: row.cash)
                            }
                        }
                    }

                    if !rep.byShift.isEmpty && mode == "all" {
                        Section("各班別彙總") {
                            ForEach(rep.byShift) { row in
                                breakdownRow(title: row.name, count: row.count, total: row.total, cash: row.cash)
                            }
                        }
                    }

                    if !rep.byCoupon.isEmpty {
                        Section("折扣碼使用統計") {
                            ForEach(rep.byCoupon) { cp in
                                HStack {
                                    Text(cp.code)
                                        .font(.subheadline.weight(.medium))
                                    Spacer()
                                    Text("\(cp.count) 次 · 折 \(POSFormat.currency(cp.discount))")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }

                    if !rep.byCategory.isEmpty {
                        Section("商品銷售明細") {
                            ForEach(rep.byCategory) { cat in
                                DisclosureGroup {
                                    ForEach(cat.items) { it in
                                        HStack {
                                            Text(it.name)
                                                .font(.caption)
                                            Spacer()
                                            Text("×\(it.qty) · \(POSFormat.currency(it.total))")
                                                .font(.caption.weight(.medium))
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                } label: {
                                    HStack {
                                        Text(cat.name)
                                            .font(.subheadline.weight(.semibold))
                                        Spacer()
                                        Text(POSFormat.currency(cat.total))
                                            .font(.subheadline.weight(.bold))
                                            .foregroundStyle(Color.accentColor)
                                    }
                                }
                            }
                        }
                    }

                    if !rep.voided.isEmpty {
                        Section("作廢明細（\(rep.voided.count)）") {
                            ForEach(rep.voided) { v in
                                VStack(alignment: .leading, spacing: 3) {
                                    HStack {
                                        Text(v.no)
                                            .font(.subheadline.weight(.semibold))
                                        Spacer()
                                        Text(POSFormat.currency(v.total))
                                            .font(.subheadline)
                                            .foregroundStyle(.red)
                                    }
                                    Text("作廢人員：\(v.voidBy.isEmpty ? "管理員" : v.voidBy)\(v.voidReason.isEmpty ? "" : " · \(v.voidReason)")")
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                } else if store.isLoadingReport {
                    Section {
                        ProgressView("載入報表中…")
                            .frame(maxWidth: .infinity)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("結帳報表")
            .navigationBarTitleDisplayMode(.inline)
            .refreshable {
                await reloadReport()
            }
            .task {
                if selectedShift.isEmpty {
                    selectedShift = store.currentShift
                }
                await reloadReport()
            }
            .onChange(of: mode) { _ in
                countedCashText = ""
                Task { await reloadReport() }
            }
            .onChange(of: selectedShift) { _ in
                countedCashText = ""
                Task { await reloadReport() }
            }
            .onChange(of: selectedTerminal) { _ in
                countedCashText = ""
                Task { await reloadReport() }
            }
            .onChange(of: store.syncDataVersion) { _ in
                Task { await reloadReport() }
            }
        }
    }

    private func reloadReport() async {
        await store.loadReport(mode: mode, shift: activeShift, terminal: selectedTerminal)
        if let cf = store.report?.cashFloat, !isEditingFloat {
            cashFloatText = "\(cf)"
        }
    }

    private func kpiCell(_ title: String, _ value: String, _ sub: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption)
                .foregroundStyle(.secondary)
            Text(value)
                .font(.title3.weight(.bold))
                .foregroundStyle(Color.accentColor)
            Text(sub)
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 4)
    }

    private func breakdownRow(title: String, count: Int, total: Int, cash: Int?) -> some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.subheadline.weight(.medium))
                if let cash {
                    Text("\(count) 筆 · 現金 \(POSFormat.currency(cash))")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                } else {
                    Text("\(count) 筆")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            Spacer()
            Text(POSFormat.currency(total))
                .font(.subheadline.weight(.bold))
        }
    }
}
