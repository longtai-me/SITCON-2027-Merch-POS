import SwiftUI
import UIKit

@main
struct SITCONMerchPOSApp: App {
    @StateObject private var store = POSStore()
    @Environment(\.scenePhase) private var scenePhase
    @State private var showSplash = true
    @State private var splashTimerStarted = false

    var body: some Scene {
        WindowGroup {
            ZStack {
                RootView()
                    .environmentObject(store)
                if showSplash {
                    // Continues the system launch screen (same logo, same place), then fades into the app.
                    SplashView()
                        .transition(.opacity)
                        .zIndex(1)
                }
            }
            // Count from when the app is actually on screen (didBecomeActive), not from the first .task:
            // a cold start can take longer than the splash itself and the user would never see it.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                startSplashDismissIfNeeded()
            }
            .task {
                if UIApplication.shared.applicationState == .active {
                    startSplashDismissIfNeeded()
                }
                // Safety net: never leave the splash up if the activation notification was missed.
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if showSplash { withAnimation(.easeOut(duration: 0.35)) { showSplash = false } }
            }
            .onChange(of: scenePhase) { newPhase in
                store.handleScenePhase(newPhase)
            }
        }
    }

    private func startSplashDismissIfNeeded() {
        guard showSplash, !splashTimerStarted else { return }
        splashTimerStarted = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.9) {
            withAnimation(.easeOut(duration: 0.35)) { showSplash = false }
        }
    }
}
