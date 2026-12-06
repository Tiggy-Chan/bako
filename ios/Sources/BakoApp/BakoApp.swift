import SwiftUI

@main
public struct BakoApp: App {
    @StateObject private var store = BakoSessionStore()

    public init() {}

    public var body: some Scene {
        WindowGroup {
            ChatView(store: store)
        }
    }
}
