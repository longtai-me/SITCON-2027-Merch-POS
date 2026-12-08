import SwiftUI
import UIKit

struct OrdersView: View {
    @EnvironmentObject private var store: POSStore
    @State private var searchText = ""
    @State private var selectedOrder: POSOrder?
    @State private var exportURL: URL?

    private var orders: [POSOrder] {
        store.ordersResponse?.orders ?? []
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                // KPI Header Row (Pixel 10 / NB55 style)
                if let resp = store.ordersResponse {
                    HStack(spacing: 10) {
                        kpiCard(
                            title: "\(resp.currentShift ?? store.currentShift) 營業",
                            amount: POSFormat.currency(resp.shiftStats?.total ?? 0),
                            subtitle: "\(resp.shiftStats?.count ?? 0) 筆 · 現金 \(POSFormat.currency(resp.shiftStats?.cash ?? 0))"
                        )
                        kpiCard(
                            title: "累計總營業",
                            amount: POSFormat.currency(resp.allStats?.total ?? 0),
                            subtitle: "\(resp.allStats?.count ?? 0) 筆"
                        )
                    }
                }

                // Inline Search Bar + Admin CSV Export
                HStack(spacing: 8) {
                    HStack(spacing: 6) {
                        Image(systemName: "magnifyingglass")
                            .foregroundStyle(.secondary)
                            .font(.subheadline)
                        TextField("搜尋單號、商品、備註、帳號或人員", text: $searchText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.search)
                            .onSubmit {
                                Task { await store.loadOrders(query: searchText) }
                            }
                        if !searchText.isEmpty {
                            Button {
                                searchText = ""
                                Task { await store.loadOrders(query: "") }
                            } label: {
                                Image(systemName: "xmark.circle.fill")
                                    .foregroundStyle(.secondary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 9)
                    .background(Color(.systemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(Color(.separator).opacity(0.5), lineWidth: 0.5)
                    )

                    if store.isAdmin {
                        Button {
                            Task {
                                exportURL = await store.exportTempFile(
                                    path: "/api/export/orders.csv",
                                    filename: "SITCON2027_orders.csv"
                                )
                            }
                        } label: {
                            Image(systemName: "square.and.arrow.up")
                                .font(.subheadline.weight(.semibold))
                                .padding(.horizontal, 12)
                                .padding(.vertical, 9)
                                .background(Color(.systemBackground))
                                .foregroundStyle(Color.accentColor)
                                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .stroke(Color.accentColor.opacity(0.5), lineWidth: 0.8)
                                )
                        }
                    }
                }

                // Orders Card List
                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text("交易紀錄（\(orders.count)）")
                            .font(.subheadline.weight(.bold))
                        Spacer()
                        if store.isLoadingOrders {
                            ProgressView().controlSize(.small)
                        }
                    }

                    if orders.isEmpty && !store.isLoadingOrders {
                        Text(searchText.isEmpty ? "尚無訂單紀錄" : "找不到符合「\(searchText)」的訂單")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 24)
                    } else {
                        LazyVStack(spacing: 10) {
                            ForEach(orders) { order in
                                Button {
                                    selectedOrder = order
                                } label: {
                                    OrderRowView(order: order)
                                        .padding(12)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .background(Color(.systemBackground))
                                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                                .stroke(Color(.separator).opacity(0.4), lineWidth: 0.5)
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
            .padding(12)
        }
        .background(Color(.systemGroupedBackground))
        .refreshable {
            await store.loadOrders(query: searchText)
        }
        .scrollDismissesKeyboard(.interactively)
        .softScrollEdges()
        .task {
            await store.loadOrders(query: searchText)
        }
        .onChange(of: store.syncDataVersion) { _ in
            Task { await store.loadOrders(query: searchText) }
        }
        .sheet(item: $selectedOrder) { order in
            OrderDetailSheet(order: order)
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

    private func kpiCard(title: String, amount: String, subtitle: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
            Text(amount)
                .font(.title3.weight(.bold))
                .foregroundStyle(Color.accentColor)
            Text(subtitle)
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .padding(12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(Color(.separator).opacity(0.4), lineWidth: 0.5)
        )
    }
}

struct OrderRowView: View {
    let order: POSOrder

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(order.no)
                    .font(.subheadline.weight(.bold))
                    .strikethrough(order.voided)
                if order.voided {
                    Text("已作廢")
                        .font(.caption2.weight(.bold))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.red.opacity(0.15))
                        .foregroundStyle(.red)
                        .clipShape(Capsule())
                }
                if order.hasBadge {
                    Image(systemName: "person.text.rectangle.fill")
                        .font(.caption)
                        .foregroundStyle(.orange)
                }
                Spacer()
                Text(POSFormat.currency(order.total))
                    .font(.headline.weight(.bold))
                    .foregroundStyle(order.voided ? .secondary : Color.accentColor)
                    .strikethrough(order.voided)
            }

            Text(order.lines.map { "\($0.name) ×\($0.qty)" }.joined(separator: "、"))
                .font(.caption)
                .foregroundStyle(.primary)
                .lineLimit(2)

            HStack(spacing: 8) {
                Text(order.timeStr)
                Text("·")
                Text(order.method)
                if !order.shift.isEmpty {
                    Text("·")
                    Text(order.shift)
                }
                if !order.cashier.isEmpty {
                    Text("·")
                    Text(order.cashier)
                }
            }
            .font(.caption2)
            .foregroundStyle(.secondary)

            if order.voided {
                let byText = order.voidBy.isEmpty ? "管理員" : order.voidBy
                Text("作廢人員：\(byText)\(order.voidReason.isEmpty ? "" : "（\(order.voidReason)）")")
                    .font(.caption2)
                    .foregroundStyle(.red)
            }
        }
        .padding(.vertical, 4)
    }
}

struct OrderDetailSheet: View {
    @EnvironmentObject private var store: POSStore
    @Environment(\.dismiss) private var dismiss
    let order: POSOrder

    @State private var previewImage: UIImage?
    @State private var isLoadingPreview = false
    @State private var showVoidSheet = false
    @State private var voidReason = ""
    @State private var printVoidSlip = true
    @State private var isWorking = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    // Metadata Card
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text(order.no)
                                .font(.title3.weight(.bold))
                            Spacer()
                            Text(POSFormat.currency(order.total))
                                .font(.title3.weight(.bold))
                                .foregroundStyle(order.voided ? .red : Color.accentColor)
                        }
                        metaRow("時間", order.timeStr)
                        metaRow("付款方式", order.method)
                        if !order.effectivePaymentRef.isEmpty {
                            metaRow("交易資訊", order.effectivePaymentRef)
                        }
                        if !order.shift.isEmpty || !order.terminal.isEmpty {
                            metaRow("班別 / 收銀台", "\(order.shift) · \(order.terminal)")
                        }
                        metaRow("收銀員", order.cashier.isEmpty ? "—" : order.cashier)
                        if !order.couponCode.isEmpty {
                            metaRow("折扣碼", "\(order.couponCode)（-\(POSFormat.currency(order.discount))）")
                        }
                        if !order.note.isEmpty {
                            metaRow("備註", order.note)
                        }
                        if order.voided {
                            metaRow("作廢人員", order.voidBy.isEmpty ? "管理員" : order.voidBy)
                            if !order.voidReason.isEmpty {
                                metaRow("作廢原因", order.voidReason)
                            }
                        }
                    }
                    .padding(14)
                    .background(Color(.systemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 14))

                    // Action Buttons
                    HStack(spacing: 10) {
                        Button {
                            Task {
                                isWorking = true
                                _ = await store.printOrder(id: order.id, label: order.voided ? "作廢單" : "收執聯・補印")
                                isWorking = false
                            }
                        } label: {
                            Label(order.voided ? "補印作廢單" : "補印收執聯", systemImage: "printer")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(isWorking || store.isPrintBusy)

                        if !order.voided {
                            Button {
                                Task {
                                    isWorking = true
                                    _ = await store.printOrder(id: order.id, label: "存根聯")
                                    isWorking = false
                                }
                            } label: {
                                Label("補印存根聯", systemImage: "doc.on.doc")
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.bordered)
                            .disabled(isWorking || store.isPrintBusy)
                        }
                    }

                    if store.isAdmin && !order.voided {
                        Button(role: .destructive) {
                            showVoidSheet = true
                        } label: {
                            Label("作廢此筆訂單（歸還庫存與折扣碼）", systemImage: "trash")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .disabled(isWorking)
                    }

                    // Receipt PNG Preview from NB55
                    VStack(alignment: .leading, spacing: 8) {
                        Text("熱感收據預覽")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        if isLoadingPreview {
                            ProgressView("載入預覽中…")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 24)
                        } else if let img = previewImage {
                            Image(uiImage: img)
                                .resizable()
                                .scaledToFit()
                                .frame(maxWidth: 320)
                                .frame(maxWidth: .infinity)
                                .padding(12)
                                .background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        } else {
                            Text("無法載入收據預覽")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(14)
                    .background(Color(.systemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                }
                .padding(16)
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle("訂單明細")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
            .scrollDismissesKeyboard(.interactively)
        .task {
                await loadPreview()
            }
            .alert("作廢訂單 \(order.no)", isPresented: $showVoidSheet) {
                TextField("作廢原因（選填）", text: $voidReason)
                Button("作廢並印作廢單", role: .destructive) {
                    Task {
                        isWorking = true
                        let ok = await store.voidOrder(id: order.id, reason: voidReason, printReceipt: true)
                        isWorking = false
                        if ok { dismiss() }
                    }
                }
                Button("僅作廢（不列印）", role: .destructive) {
                    Task {
                        isWorking = true
                        let ok = await store.voidOrder(id: order.id, reason: voidReason, printReceipt: false)
                        isWorking = false
                        if ok { dismiss() }
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("作廢後將自動歸還商品庫存與折扣碼額度，此動作無法復原。")
            }
        }
    }

    private func metaRow(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .font(.caption)
                .foregroundStyle(.secondary)
                .frame(width: 82, alignment: .leading)
            Text(value)
                .font(.caption.weight(.medium))
            Spacer()
        }
    }

    private func loadPreview() async {
        isLoadingPreview = true
        defer { isLoadingPreview = false }
        let label = order.voided ? "作廢單" : "收執聯"
        if let data = try? await store.api.fetchOrderPreviewPNG(orderId: order.id, label: label),
           let img = UIImage(data: data) {
            previewImage = img
        }
    }
}
