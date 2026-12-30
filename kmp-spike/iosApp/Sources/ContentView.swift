import SwiftUI
import Shared

struct ContentView: View {
    @State private var greetText: String = Greeting().greet()
    @State private var zenText: String = "(not fetched)"
    private let apiClient = ApiClient()

    var body: some View {
        VStack(spacing: 16) {
            Text("BRIS KMP Spike").font(.headline)
            Text(greetText)
                .multilineTextAlignment(.center)
                .font(.body)
            Text(zenText)
                .multilineTextAlignment(.center)
                .foregroundColor(.secondary)
            Button("Ktor GET api.github.com/zen") {
                zenText = "loading..."
                apiClient.fetchZen { text, error in
                    DispatchQueue.main.async {
                        if let text = text {
                            zenText = text
                        } else {
                            zenText = "ERR: \(error?.localizedDescription ?? "unknown")"
                        }
                    }
                }
            }
            .buttonStyle(.borderedProminent)
        }
        .padding()
    }
}