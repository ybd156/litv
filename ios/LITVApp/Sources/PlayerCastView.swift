import Foundation
import SwiftUI

// 播放页投屏选择弹层。2026-11-23 从 PlayerView.swift 逐字搬出，行为零变化。
//
// 为什么无状态：只读 castLoading / renderers / castTip；重新搜索与发起投屏
// 以闭包注入；关闭弹层用 @Binding（写回父视图同一个 Bool）。

struct PlayerCastSheet: View {
    let castLoading: Bool
    let renderers: [DlnaRenderer]
    let castTip: String?
    @Binding var showCast: Bool
    let onReload: () async -> Void
    let onCast: (DlnaRenderer) async -> Void

    var body: some View {
        NavigationStack {
            List {
                if castLoading {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text("正在搜索可投屏设备…").foregroundColor(.gray)
                    }
                    .listRowBackground(Color.clear)
                } else if renderers.isEmpty {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("没找到可投屏的设备\n确认电视/盒子已开机，且和 NAS 在同一个局域网")
                            .foregroundColor(.gray)
                            .font(.system(size: 13))
                        Button("重新搜索") { Task { await onReload() } }
                            .font(.caption)
                            .frame(minHeight: 44)
                    }
                    .listRowBackground(Color.clear)
                }
                ForEach(renderers) { r in
                    Button {
                        Task { await onCast(r) }
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(r.name).foregroundColor(.primary)
                            if !r.model.isEmpty {
                                Text(r.model).font(.caption).foregroundColor(.gray)
                            }
                        }
                        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel("投屏到 \(r.name)\(r.model.isEmpty ? "" : "，\(r.model)")")
                }
                if let tip = castTip {
                    Text(tip).font(.caption).foregroundColor(.orange)
                }
            }
            .navigationTitle("投屏到")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        Task { await onReload() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                            .frame(minWidth: 44, minHeight: 44)
                    }
                    .disabled(castLoading)
                    .accessibilityLabel("重新搜索可投屏设备")
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("关闭") { showCast = false }
                        .frame(minWidth: 44, minHeight: 44)
                }
            }
        }
    }
}
