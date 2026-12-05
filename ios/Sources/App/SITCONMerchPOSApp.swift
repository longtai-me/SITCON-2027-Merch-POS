import SwiftUI

@main
struct SITCONMerchPOSApp: App {
    @StateObject private var store = POSStore()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
        }
    }
}
