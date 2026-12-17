package com.shofast.app.domain.accessibility

/**
 * Selector definition supporting multi-strategy matching (Indonesian primary + English fallback,
 * optional viewId resource name hints, and className fallbacks).
 */
data class NodeSelectorSpec(
    val textOrDescCandidates: List<String> = emptyList(),
    val viewIdHints: List<String> = emptyList(),
    val classNameHints: List<String> = emptyList(),
    val preferEditable: Boolean = false,
    val exactTextMatchOnly: Boolean = false,
    val excludeTextSubstrings: List<String> = emptyList(),
    val excludeChecked: Boolean = false,
    val requireClickableTarget: Boolean = false,
    val maxTextLength: Int = Int.MAX_VALUE,
)

/**
 * Centralized, modular `com.shopee.id` (Indonesian primary + EN fallback) selector registry
 * for `STATE_1..7` — ready for instant field calibration on Samsung Galaxy A53 & A54 after
 * capturing Live Node Inspector dumps.
 */
object ShopeeSelectorRegistry {

    const val SHOPEE_PACKAGE_NAME = "com.shopee.id"

    // Anti-Bot Rule #2 (AGENTS.md): ShoFast must NEVER click or read Affiliate Commission Reports
    val FORBIDDEN_COMMISSION_UI_TERMS: List<String> = listOf(
        "Laporan Komisi",
        "Komisi Affiliate",
        "Penghasilan Affiliate",
        "Commission Report",
    )

    // STATE 1: Promo popup dismiss buttons & Video tab + Create (+)
    val PROMO_POPUP_DISMISS = NodeSelectorSpec(
        textOrDescCandidates = listOf("Tutup", "Nanti", "Lewati", "Lain Kali", "Close", "Later", "Skip", "✕", "×"),
        viewIdHints = listOf("close_btn", "btn_close", "iv_close", "popup_close", "dismiss"),
        exactTextMatchOnly = true,
        requireClickableTarget = true,
        maxTextLength = 24,
    )

    val HOME_VIDEO_TAB = NodeSelectorSpec(
        textOrDescCandidates = listOf("Video", "Live & Video", "Shopee Video"),
        viewIdHints = listOf("tab_video", "video_tab", "live_video_tab"),
        maxTextLength = 32,
    )

    val VIDEO_CREATE_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Buat Video", "Posting Video", "Unggah Video", "Buat", "Kamera", "+", "Create"),
        viewIdHints = listOf("btn_create", "ic_create", "video_create", "camera_btn", "post_video_btn"),
        requireClickableTarget = true,
        maxTextLength = 24,
    )

    // STATE 2: Gallery picker & Next button
    val CAMERA_GALLERY_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Galeri", "Unggah", "Album", "Gallery", "Upload"),
        viewIdHints = listOf("btn_gallery", "gallery_btn", "upload_btn", "iv_gallery"),
        exactTextMatchOnly = true,
        requireClickableTarget = true,
        maxTextLength = 24,
    )

    val GALLERY_VIDEO_TAB = NodeSelectorSpec(
        textOrDescCandidates = listOf("Video", "Videos"),
        viewIdHints = listOf("tab_video", "gallery_tab_video"),
    )

    val EDITOR_NEXT_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Lanjutkan", "Berikutnya", "Lanjut", "Next", "Continue"),
        viewIdHints = listOf("btn_next", "next_btn", "tv_next", "continue_btn"),
    )

    // STATE 3: Video editor screen indicator / Next (keeps Suara Asli untouched)
    val VIDEO_EDITOR_SCREEN_CUES = NodeSelectorSpec(
        textOrDescCandidates = listOf("Suara Asli", "Tambah Suara", "Teks", "Stiker", "Efek", "Filter", "Original Sound"),
    )

    // STATE 4: Post detail caption EditText
    val CAPTION_INPUT_FIELD = NodeSelectorSpec(
        textOrDescCandidates = listOf(
            "Tambahkan deskripsi",
            "Tulis deskripsi",
            "Tambahkan caption",
            "Tulis caption",
            "Deskripsi video",
            "Add description",
            "Write a caption",
        ),
        viewIdHints = listOf("et_caption", "et_description", "caption_input", "description_input", "edit_caption"),
        classNameHints = listOf("EditText"),
        preferEditable = true,
    )

    // STATE 5: Attach Affiliate Products (1..6)
    val ADD_PRODUCT_ENTRY_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf(
            "Tambah Produk",
            "Tambah Keranjang",
            "Tambahkan Produk",
            "Tambah Tautan",
            "Add Product",
            "Add Products",
        ),
        viewIdHints = listOf("btn_add_product", "add_product", "product_anchor", "attach_product"),
        requireClickableTarget = true,
        maxTextLength = 32,
    )

    val PRODUCT_SEARCH_INPUT = NodeSelectorSpec(
        textOrDescCandidates = listOf(
            "Cari produk",
            "Cari nama produk",
            "Tempel tautan",
            "Masukkan tautan",
            "Cari",
            "Search product",
            "Search",
        ),
        viewIdHints = listOf("et_search", "search_input", "product_search", "search_edit"),
        classNameHints = listOf("EditText"),
        preferEditable = true,
    )

    val PRODUCT_SEARCH_SUBMIT = NodeSelectorSpec(
        textOrDescCandidates = listOf("Cari", "Search"),
        viewIdHints = listOf("btn_search", "iv_search", "search_btn"),
        exactTextMatchOnly = true,
        requireClickableTarget = true,
        maxTextLength = 24,
    )

    val PRODUCT_ADD_RESULT_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Tambah", "Pilih", "Tambahkan", "Add", "Select"),
        viewIdHints = listOf("btn_add_item", "product_add_btn", "btn_select_product", "cb_select"),
        exactTextMatchOnly = true,
        excludeTextSubstrings = listOf(
            "Tambah Produk",
            "Tambah Keranjang",
            "Tambahkan Produk",
            "Ditambahkan",
            "Terpilih",
            "Added",
            "Selected",
        ),
        excludeChecked = true,
        requireClickableTarget = true,
        maxTextLength = 24,
    )

    val PRODUCT_PICKER_DONE_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Selesai", "Simpan", "Konfirmasi", "Lanjutkan", "Done", "Confirm", "Save"),
        viewIdHints = listOf("btn_done", "btn_confirm", "btn_save_products", "confirm_btn"),
    )

    // STATE 6: Pre-post safety check — external social share keywords (must be OFF)
    val EXTERNAL_SOCIAL_SHARE_KEYWORDS: List<String> = listOf(
        "WhatsApp",
        "Instagram",
        "Facebook",
        "TikTok",
        "Bagikan ke",
        "Share to",
        "Auto-share",
        "Bagikan otomatis",
    )

    // STATE 7: Post & Verify confirmation
    val FINAL_POST_BUTTON = NodeSelectorSpec(
        textOrDescCandidates = listOf("Posting", "Unggah", "Terbitkan", "Post", "Publish"),
        viewIdHints = listOf("btn_post", "btn_publish", "post_btn", "publish_btn"),
    )

    val UPLOAD_SUCCESS_INDICATORS: List<String> = listOf(
        "Berhasil diposting",
        "Video berhasil diunggah",
        "Postingan berhasil",
        "Berhasil diunggah",
        "Video diposting",
        "Posted successfully",
        "Upload complete",
        "Berhasil diterbitkan",
    )
}
