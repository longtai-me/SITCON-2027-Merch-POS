import SwiftUI

struct CheckoutView: View {
    @EnvironmentObject private var store: POSStore
    @Environment(\.horizontalSizeClass) private var sizeClass
    @State private var showCustomItemAlert = false
    @State private var customItemName = ""
    @State private var customItemPrice = ""

    private var activeItems: [CatalogItem] {
        if let cat = store.categories.first(where: { $0.name == store.selectedCategory }) {
            return cat.items
        }
        return store.categories.first?.items ?? []
    }

    var body: some View {
        VStack(spacing: 0) {
            if sizeClass == .regular {
                HStack(spacing: 0) {
                    catalogArea(inlineCheckout: false)
                        .frame(maxWidth: .infinity)
                    Divider()
                    CartCheckoutPanel(onFinished: {})
                        .frame(width: 390)
                        .background(Color(.systemGroupedBackground))
                }
            } else {
                catalogArea(inlineCheckout: true)
            }
        }
        .background(Color(.systemGroupedBackground))
        .onAppear { store.setCheckoutVisible(true) }
        .onDisappear { store.setCheckoutVisible(false) }
        .alert("新增自訂商品（其他）", isPresented: $showCustomItemAlert) {
            TextField("品名（例如：加購紙袋）", text: $customItemName)
            TextField("單價（整數）", text: $customItemPrice)
                .keyboardType(.numberPad)
            Button("加入購物車") {
                if let p = Int(customItemPrice.trimmingCharacters(in: .whitespacesAndNewlines)), p >= 0 {
                    store.addCustomItem(name: customItemName, price: p)
                } else {
                    store.showToast("請輸入有效單價金額", isError: true)
                }
                customItemName = ""
                customItemPrice = ""
            }
            Button("取消", role: .cancel) {
                customItemName = ""
                customItemPrice = ""
            }
        } message: {
            Text("臨時商品將歸類於「其他」並納入結帳與報表統計。")
        }
    }

    private func catalogArea(inlineCheckout: Bool) -> some View {
        VStack(spacing: 0) {
            // Category Chips (Pixel 10 style)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(store.categories) { cat in
                        let selected = cat.name == store.selectedCategory
                        Button {
                            guard !store.isSubmittingCheckout else { return }
                            store.selectedCategory = cat.name
                        } label: {
                            Text(cat.name)
                                .font(.subheadline.weight(selected ? .bold : .medium))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(selected ? Color.accentColor : Color(.systemBackground))
                                .foregroundStyle(selected ? .white : .primary)
                                .clipShape(Capsule())
                                .overlay(
                                    Capsule()
                                        .stroke(selected ? Color.clear : Color(.separator), lineWidth: 0.5)
                                )
                        }
                        .disabled(store.isSubmittingCheckout)
                    }

                    Button {
                        guard !store.isSubmittingCheckout else { return }
                        showCustomItemAlert = true
                    } label: {
                        Label("其他", systemImage: "plus")
                            .font(.subheadline.weight(.medium))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(Color(.systemBackground))
                            .foregroundStyle(Color.accentColor)
                            .clipShape(Capsule())
                            .overlay(
                                Capsule()
                                    .stroke(Color.accentColor.opacity(0.6), lineWidth: 0.8)
                            )
                    }
                    .disabled(store.isSubmittingCheckout)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
            }
            .background(Color(.systemGroupedBackground))

            // 2-Column Product Grid + Inline Checkout Cards (Pixel 10 layout)
            ScrollView {
                VStack(spacing: 14) {
                    let columns = inlineCheckout
                        ? [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)]
                        : [GridItem(.adaptive(minimum: 155, maximum: 220), spacing: 12)]
                    LazyVGrid(columns: columns, spacing: 10) {
                        ForEach(activeItems) { item in
                            let inCartQty = store.cart.first(where: { $0.key == item.id })?.qty ?? 0
                            ProductCardView(
                                item: item,
                                inCartQty: inCartQty,
                                onAdd: {
                                    guard !store.isSubmittingCheckout else { return }
                                    store.addToCart(item)
                                },
                                onDecrement: {
                                    guard !store.isSubmittingCheckout else { return }
                                    store.updateCartQty(key: item.id, delta: -1)
                                }
                            )
                        }
                    }

                    if inlineCheckout {
                        CartCheckoutCardsContent(onFinished: {})
                    }
                }
                .padding(.horizontal, 12)
                .padding(.top, 4)
                .padding(.bottom, 24)
            }
            .softScrollEdges()
            .scrollDismissesKeyboard(.interactively)
            .refreshable {
                await store.refreshInfo()
            }
        }
    }
}

struct ProductCardView: View {
    let item: CatalogItem
    let inCartQty: Int
    let onAdd: () -> Void
    let onDecrement: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button(action: onAdd) {
                VStack(alignment: .leading, spacing: 8) {
                    HStack(alignment: .top) {
                        Text(item.name)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(item.isSoldOut ? .secondary : .primary)
                            .multilineTextAlignment(.leading)
                            .lineLimit(2)
                        Spacer(minLength: 4)
                        if inCartQty > 0 {
                            Text("\(inCartQty)")
                                .font(.caption.weight(.bold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 7)
                                .padding(.vertical, 2)
                                .background(Color.accentColor)
                                .clipShape(Capsule())
                        }
                    }

                    Spacer(minLength: 2)

                    HStack(alignment: .bottom) {
                        Text(POSFormat.currency(item.price))
                            .font(.headline.weight(.bold))
                            .foregroundStyle(item.isSoldOut ? .secondary : Color.accentColor)
                        Spacer()
                        if item.stockLimit >= 0 {
                            Text(item.isSoldOut ? "已售完" : "剩 \(item.remaining)")
                                .font(.caption2.weight(.semibold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(stockColor.opacity(0.14))
                                .foregroundStyle(stockColor)
                                .clipShape(Capsule())
                        }
                    }

                    if item.perBadgeLimit > 0 {
                        Label("限領 \(item.perBadgeLimit)", systemImage: "person.text.rectangle")
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(.orange)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(item.isSoldOut)

            if inCartQty > 0 {
                HStack(spacing: 0) {
                    Button(action: onDecrement) {
                        Image(systemName: inCartQty == 1 ? "trash" : "minus")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(inCartQty == 1 ? .red : .primary)
                            .frame(maxWidth: .infinity, minHeight: 28)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)

                    Text("\(inCartQty)")
                        .font(.caption.weight(.bold))
                        .frame(minWidth: 26)

                    Button(action: onAdd) {
                        Image(systemName: "plus")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(Color.accentColor)
                            .frame(maxWidth: .infinity, minHeight: 28)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(item.isSoldOut)
                }
                .background(Color(.secondarySystemBackground))
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, minHeight: 108, maxHeight: .infinity, alignment: .topLeading)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(inCartQty > 0 ? Color.accentColor : Color(.separator).opacity(0.4), lineWidth: inCartQty > 0 ? 1.5 : 0.5)
        )
        .opacity(item.isSoldOut ? 0.55 : 1)
    }

    private var stockColor: Color {
        if item.isSoldOut { return .red }
        if item.isLowStock { return .orange }
        return .secondary
    }
}

// MARK: - Cart & Checkout Panel

struct CartCheckoutPanel: View {
    let onFinished: () -> Void

    var body: some View {
        ScrollView {
            CartCheckoutCardsContent(onFinished: onFinished)
                .padding(14)
        }
        .softScrollEdges()
        .scrollDismissesKeyboard(.interactively)
        .background(Color(.systemGroupedBackground))
    }
}

struct CartCheckoutCardsContent: View {
    @EnvironmentObject private var store: POSStore
    let onFinished: () -> Void
    @State private var showConfirmCheckout = false

    var body: some View {
        VStack(spacing: 12) {
            cartItemsSection
            couponSection
            badgeNFCSection
            paymentSection
            checkoutSubmitSection
        }
    }

    private var cartItemsSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("已選商品（\(store.cartItemCount)）")
                    .font(.subheadline.weight(.bold))
                Spacer()
                if !store.cart.isEmpty {
                    Button("清空", role: .destructive) {
                        store.clearCart()
                    }
                    .font(.caption)
                }
            }

            if store.cart.isEmpty {
                Text("尚未加入任何商品")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 16)
            } else {
                ForEach(store.cart) { line in
                    HStack(spacing: 10) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(line.name)
                                .font(.subheadline.weight(.medium))
                                .lineLimit(2)
                            Text("\(POSFormat.currency(line.price)) × \(line.qty) = \(POSFormat.currency(line.amount))")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        HStack(spacing: 6) {
                            Button {
                                store.updateCartQty(key: line.key, delta: -1)
                            } label: {
                                Image(systemName: "minus.circle.fill")
                                    .font(.title3)
                                    .foregroundStyle(.secondary)
                                    .frame(width: 30, height: 30)
                            }
                            .buttonStyle(.borderless)

                            Text("\(line.qty)")
                                .font(.subheadline.weight(.bold))
                                .frame(minWidth: 22)

                            Button {
                                store.updateCartQty(key: line.key, delta: 1)
                            } label: {
                                Image(systemName: "plus.circle.fill")
                                    .font(.title3)
                                    .foregroundStyle(Color.accentColor)
                                    .frame(width: 30, height: 30)
                            }
                            .buttonStyle(.borderless)

                            Button(role: .destructive) {
                                store.removeFromCart(key: line.key)
                            } label: {
                                Image(systemName: "trash")
                                    .font(.subheadline)
                                    .foregroundStyle(.red)
                                    .frame(width: 30, height: 30)
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                    if line.id != store.cart.last?.id {
                        Divider()
                    }
                }
            }
        }
        .padding(14)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private var couponSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("折扣碼")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)

            HStack(spacing: 8) {
                TextField("輸入折扣碼（選填）", text: $store.couponInput)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .padding(10)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 8))

                if store.appliedCoupon != nil {
                    Button("移除", role: .destructive) {
                        store.removeCoupon()
                    }
                    .buttonStyle(.bordered)
                } else {
                    Button("套用") {
                        Task { await store.applyCoupon() }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(store.couponInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || store.cart.isEmpty)
                }
            }

            if let cp = store.appliedCoupon, cp.ok {
                HStack {
                    Label(cp.label ?? (cp.code ?? ""), systemImage: "tag.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Color.accentColor)
                    Spacer()
                    Text("-\(POSFormat.currency(store.cartDiscount))")
                        .font(.caption.weight(.bold))
                        .foregroundStyle(Color.accentColor)
                }
            }
        }
        .padding(14)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private var badgeNFCSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label("會眾名牌（選填，限領商品必掃）", systemImage: "wave.3.right.circle.fill")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(store.cartRequiresBadge && store.badgeUid.isEmpty ? .orange : .secondary)
                Spacer()
                if !store.badgeUid.isEmpty {
                    Button("清除") {
                        store.badgeUid = ""
                    }
                    .font(.caption)
                }
            }

            HStack(spacing: 8) {
                TextField("14 碼名牌 UID", text: $store.badgeUid)
                    .font(.system(.subheadline, design: .monospaced))
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .padding(10)
                    .frame(minWidth: 0, maxWidth: .infinity)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 8))

                Button {
                    if store.b1NfcIsPolling {
                        store.toggleB1NfcAutoListen()
                    } else {
                        store.tapScanBadgeViaB1()
                    }
                } label: {
                    if store.b1NfcIsPolling {
                        HStack(spacing: 4) {
                            ProgressView().controlSize(.mini).tint(.white)
                            Text("待命中")
                                .font(.caption.weight(.semibold))
                                .lineLimit(1)
                        }
                    } else if store.b1NfcConnectedName != nil && !store.badgeUid.isEmpty {
                        Label("重刷", systemImage: "arrow.clockwise")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                    } else {
                        Label("B1 感應", systemImage: "dot.radiowaves.left.and.right")
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                    }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.small)
                .fixedSize(horizontal: true, vertical: false)
                .tint(store.b1NfcIsPolling ? Color.accentColor : (store.cartRequiresBadge && !store.isBadgeFormatValid ? .orange : .accentColor))

                if NFCBadgeReader.isAvailable {
                    Button {
                        store.scanAttendeeBadge()
                    } label: {
                        Image(systemName: "wave.3.right")
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .accessibilityLabel("使用本機 NFC 感應")
                }
            }

            HStack(spacing: 8) {
                if let b1Name = store.b1NfcConnectedName {
                    if store.b1NfcIsPolling {
                        Text("● \(b1Name) 自動感應中（直接放上名牌即可）")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(Color.accentColor)
                    } else if !store.b1NfcAutoListen {
                        Text("已暫停 \(b1Name) 自動感應")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        Text("已連線 \(b1Name)（清空名牌或結帳後自動續掃）")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button(store.b1NfcAutoListen ? "暫停" : "開啟") {
                        store.toggleB1NfcAutoListen()
                    }
                    .font(.caption.weight(.medium))
                    Button("切換") {
                        store.openB1NfcPicker()
                    }
                    .font(.caption.weight(.medium))
                } else {
                    Text("免付費開發者帳號可用 B1 藍牙自動感應名牌")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                    Button("選取 B1") {
                        store.openB1NfcPicker()
                    }
                    .font(.caption.weight(.medium))
                }
            }

            if store.isBadgeFormatValid {
                Text("✓ 有效名牌（尾碼 ****\(store.normalizedBadgeUid.suffix(4))）")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.accentColor)
            } else if !store.badgeUid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Text("⚠️ 請輸入 14 位十六進位 UID")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.orange)
            }
        }
        .padding(14)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(store.cartRequiresBadge && store.badgeUid.isEmpty ? Color.orange : Color.clear, lineWidth: 1.5)
        )
        .sheet(isPresented: $store.showB1NfcPicker, onDismiss: { store.closeB1NfcPicker() }) {
            B1NfcPickerSheet()
                .environmentObject(store)
                .toastOverlay(store: store)
        }
    }

    private var paymentSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("付款方式")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 84), spacing: 8)], spacing: 8) {
                ForEach(store.availableMethods, id: \.self) { m in
                    let selected = store.paymentMethod == m
                    Button {
                        store.paymentMethod = m
                    } label: {
                        Text(m)
                            .font(.subheadline.weight(selected ? .bold : .medium))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 9)
                            .background(selected ? Color.accentColor : Color(.secondarySystemBackground))
                            .foregroundStyle(selected ? .white : .primary)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    .buttonStyle(.plain)
                }
            }

            if store.paymentMethod == "現金" {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Text("實收現金")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        Spacer()
                        Text(store.cashChange >= 0 ? "找零 \(POSFormat.currency(store.cashChange))" : "尚缺 \(POSFormat.currency(-store.cashChange))")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(store.cashChange >= 0 ? Color.accentColor : .red)
                    }

                    TextField("留空代表剛好 \(POSFormat.currency(store.cartTotal))", text: $store.cashPaidText)
                        .keyboardType(.numberPad)
                        .padding(10)
                        .background(Color(.secondarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 8))

                    HStack(spacing: 6) {
                        quickCashChip(title: "剛好") { store.cashPaidText = "" }
                        quickCashChip(title: "$100") { addCash(100) }
                        quickCashChip(title: "$500") { addCash(500) }
                        quickCashChip(title: "$1000") { addCash(1000) }
                    }
                }
            } else if store.paymentMethod == "轉帳" || store.paymentMethod == "LINE Pay" {
                VStack(alignment: .leading, spacing: 6) {
                    Text(store.paymentMethod == "轉帳" ? "轉帳帳戶 / 後五碼（選填）" : "LINE Pay 交易編號（選填）")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    TextField(
                        store.paymentMethod == "轉帳" ? "例如：郵局 12345" : "輸入交易編號供對帳",
                        text: $store.paymentRef
                    )
                    .padding(10)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text("備註（選填）")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                TextField("輸入訂單備註", text: $store.orderNote)
                    .padding(10)
                    .background(Color(.secondarySystemBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        }
        .padding(14)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func quickCashChip(title: String, action: @escaping () -> Void) -> some View {
        Button(title, action: action)
            .font(.caption.weight(.semibold))
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(Color(.secondarySystemBackground))
            .clipShape(Capsule())
    }

    private func addCash(_ delta: Int) {
        let current = Int(store.cashPaidText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 0
        store.cashPaidText = "\(current + delta)"
    }

    private var checkoutSubmitSection: some View {
        VStack(spacing: 10) {
            HStack {
                Text("小計")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Spacer()
                Text(POSFormat.currency(store.cartSubtotal))
                    .font(.subheadline)
            }
            if store.cartDiscount > 0 {
                HStack {
                    Text("折扣")
                        .font(.subheadline)
                        .foregroundStyle(Color.accentColor)
                    Spacer()
                    Text("-\(POSFormat.currency(store.cartDiscount))")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Color.accentColor)
                }
            }
            Divider()
            HStack {
                Text("應收總計")
                    .font(.headline)
                Spacer()
                Text(POSFormat.currency(store.cartTotal))
                    .font(.title2.weight(.bold))
                    .foregroundStyle(Color.accentColor)
            }

            Button {
                showConfirmCheckout = true
            } label: {
                HStack {
                    if store.isSubmittingCheckout {
                        ProgressView().tint(.white)
                    }
                    Text(store.isOffline
                         ? "主機離線（已鎖定結帳）"
                         : (store.printerTarget == "none"
                            ? "結帳（不出單） \(POSFormat.currency(store.cartTotal))"
                            : "結帳並送出列印 \(POSFormat.currency(store.cartTotal))"))
                        .font(.headline)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
            }
            .buttonStyle(.borderedProminent)
            .disabled(store.cart.isEmpty || store.isSubmittingCheckout || store.isOffline)
            .confirmationDialog("確認結帳並送出列印？", isPresented: $showConfirmCheckout, titleVisibility: .visible) {
                Button("確認結帳 \(POSFormat.currency(store.cartTotal))（\(store.paymentMethod)）") {
                    Task {
                        await store.submitCheckout()
                        if store.cart.isEmpty {
                            onFinished()
                        }
                    }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text(checkoutConfirmSummary)
            }
        }
        .padding(14)
        .background(Color(.systemBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private var checkoutConfirmSummary: String {
        var parts = ["共 \(store.cartItemCount) 件，應收 \(POSFormat.currency(store.cartTotal))（\(store.paymentMethod)）"]
        if store.paymentMethod == "現金" {
            if store.cashPaidText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                parts.append("實收剛好 \(POSFormat.currency(store.cartTotal))，找零 $0")
            } else {
                parts.append("實收 \(POSFormat.currency(store.cashPaidValue))，找零 \(POSFormat.currency(max(0, store.cashChange)))")
            }
        }
        return parts.joined(separator: "\n")
    }
}

struct B1NfcPickerSheet: View {
    @EnvironmentObject private var store: POSStore
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if let connected = store.b1NfcConnectedName {
                    Section("目前連線的 B1 感應器") {
                        HStack {
                            Label(connected, systemImage: "checkmark.circle.fill")
                                .foregroundStyle(Color.accentColor)
                            Spacer()
                            Button("中斷", role: .destructive) {
                                store.disconnectB1Nfc(forget: true)
                            }
                            .font(.subheadline)
                        }
                    }
                }

                Section {
                    if store.b1NfcDiscovered.isEmpty {
                        HStack(spacing: 10) {
                            ProgressView()
                            Text("正在搜尋附近的 NIIMBOT B1（B1-SITCON-*）…")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        .padding(.vertical, 8)
                    } else {
                        ForEach(store.b1NfcDiscovered) { dev in
                            Button {
                                store.connectB1Nfc(dev.id)
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(dev.name)
                                            .font(.body.weight(.semibold))
                                            .foregroundStyle(.primary)
                                        Text("訊號強度 \(dev.rssi) dBm")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Image(systemName: "chevron.right")
                                        .font(.caption)
                                        .foregroundStyle(.tertiary)
                                }
                            }
                        }
                    }
                } header: {
                    Text("附近的 B1 出單機（BLE 感應名牌）")
                } footer: {
                    Text("連線後點「B1 感應」並將會眾名牌貼近 B1 機身感應區，即可免付費 Apple 開發者帳號讀取 7-byte NTAG 名牌，且不影響藍牙出單。")
                }
            }
            .navigationTitle("選擇 B1 名牌感應器")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("關閉") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button("重新掃描") {
                        store.b1NfcReader.startDiscovery()
                    }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}
