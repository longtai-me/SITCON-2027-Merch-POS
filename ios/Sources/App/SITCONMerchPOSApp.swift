import SwiftUI

@main
struct SITCONMerchPOSApp: App {
    @StateObject private var store = POSStore()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(store)
                .onChange(of: scenePhase) { newPhase in
                    store.handleScenePhase(newPhase)
                }
        }
    }
}
