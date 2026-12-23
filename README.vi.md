<div align="center">
  <img src="docs/assets/falcon-icon.png" alt="Logo FALCON" width="128" />
  <h1>FALCON — Ứng Dụng Tải Video Đa Nền Tảng Cho Android</h1>
  <p>
    <strong>YouTube 4K60 · Song Ngữ VI + EN · Nhúng Phụ Đề · TikTok Không Logo · Story Facebook & Instagram</strong>
  </p>
  <p>
    <a href="README.md">English</a> ·
    <a href="#tải-xuống">Tải v6.5.6</a> ·
    <a href="#tính-năng-nổi-bật">Tính năng</a> ·
    <a href="#hướng-dẫn-nhanh">Cách dùng</a> ·
    <a href="#tự-build-từ-mã-nguồn">Build mã nguồn</a>
  </p>
  <img src="docs/assets/falcon-banner.png" alt="Banner FALCON" width="760" />
</div>

---

## Giới Thiệu

**FALCON** chạy trực tiếp bộ lõi **yt-dlp + FFmpeg + Aria2c** ngay trên điện thoại Android (IP dân cư của chính thiết bị), giúp tải nhanh, chất lượng gốc và ổn định mà không phụ thuộc máy chủ trung gian.

### Tính Năng Nổi Bật
- **Tải video chuẩn gốc đến 4K60:** Hỗ trợ `Max 4K`, `1080p Full HD`, `720p`, `480p`, ghi nhớ chính xác thiết lập người dùng đã chọn.
- **Song ngữ VI + EN & Nhúng phụ đề mềm:** Gộp đồng thời 2 bản giọng nói (tiếng Anh gốc + lồng tiếng Việt cho các kênh như MrBeast, Mark Rober) và phụ đề VI/EN vào cùng 1 tệp — xem offline và chuyển giọng tức thì bằng **KMPlayer**, **VLC** hoặc **MPV**.
- **Tách nhạc chất lượng cao:** Xuất **MP3 320k**, **M4A (AAC)**, **FLAC Lossless** hoặc tải riêng phụ đề `.SRT`, cho phép chọn track giọng nói mong muốn.
- **Hỗ trợ mạnh MXH & Story:** Xử lý chuẩn link rút gọn Facebook `/share/v/`, định vị đúng Story Facebook/Instagram mục tiêu, tải TikTok/Douyin không logo, X (Twitter), LinkedIn và luồng HLS.
- **Tốc độ cao & Tiện lợi cho Creator:** Tăng tốc Aria2c 16 luồng, chạy nền Foreground Service khi tắt màn hình, tự lưu vào Bộ sưu tập (`Movies/PhongVuDownloader`) và mở nhanh sang **CapCut**.
- **An toàn & Minh bạch:** Cookies đăng nhập 1 chạm (dành cho Story riêng tư) chỉ lưu cục bộ trên máy, không gửi ra máy chủ bên ngoài.

---

## Tải Xuống

**Phiên bản mới nhất: `v6.5.6` (`versionCode 32` · `136.5 MB` · Android 7.0+)**

| Kênh tải | Liên kết | Ghi chú |
|---|---|---|
| **APKPure chính thức (Trực tiếp)** | [apkpure.com/p/com.phongvu.videodownloader](https://apkpure.com/p/com.phongvu.videodownloader) | Bản APK đã kiểm duyệt trực tiếp trên APKPure |
| **Ủng hộ tác giả qua Link4M → APKPure** | [link4m.net/zKvuLs](https://link4m.net/zKvuLs) | Liên kết qua Link4M đến trang FALCON trên APKPure |
| **Link dự phòng (Link4M → Google Drive)** | [link4m.net/X4eO9](https://link4m.net/X4eO9) | Bản APK dự phòng trên Google Drive |

Các link Link4M có quảng cáo; có thể dùng link tải trực tiếp nếu muốn.

### Tải bản Windows riêng

Tệp EXE Windows là bản tải riêng; kho mã này chứa mã nguồn Android.

- [Tải EXE Windows qua Link4M](https://link4m.net/Krzr6qh) (có quảng cáo)
- [Tải EXE Windows trực tiếp trên Google Drive](https://drive.google.com/file/d/1nrYET58lEBbkbN7zh5n4jEENXbfDeBkd/view?usp=drive_link)
---

## Hướng Dẫn Nhanh

1. Tải và cài đặt **FALCON v6.5.6** trên máy Android.
2. Trên YouTube, TikTok, Facebook, Instagram, X hoặc LinkedIn → nhấn **Chia sẻ → Sao chép liên kết** (hoặc chia sẻ thẳng vào FALCON).
3. Mở FALCON, bấm **Dán**, chọn chất lượng (`Max 4K`, `1080p`, `MP3 320k`...) và chế độ **Song ngữ VI + EN** nếu cần.
4. Nhấn **Tải xuống** — tệp tự động lưu vào **Thư viện** và **Bộ sưu tập**.

---

## Tự Build Từ Mã Nguồn

```bash
git clone https://github.com/nguyenvuu190911-gif/falcon.git
cd falcon
cp keystore.properties.example keystore.properties
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

---

## Giấy Phép & Trách Nhiệm

Dự án phát hành theo giấy phép **GNU GPLv3** ([LICENSE](LICENSE)). Chỉ sử dụng ứng dụng cho nội dung bạn có quyền lưu trữ hợp pháp hoặc thuộc giấy phép mở.

Phát triển bởi **Phong Vu** (`phongvu-dev` · **FALCON Studio**) — Liên hệ: `nguyenvuu190911@gmail.com`.
