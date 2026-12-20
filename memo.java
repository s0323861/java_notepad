import javax.print.attribute.HashPrintRequestAttributeSet;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.CaretEvent;
import javax.swing.event.CaretListener;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.MenuEvent;
import javax.swing.event.MenuListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.text.BadLocationException;
import javax.swing.undo.CannotRedoException;
import javax.swing.undo.CannotUndoException;
import javax.swing.undo.CompoundEdit;
import javax.swing.undo.UndoManager;
import javax.swing.undo.UndoableEdit;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.desktop.QuitEvent;
import java.awt.desktop.QuitResponse;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetAdapter;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.print.PageFormat;
import java.awt.print.Printable;
import java.awt.print.PrinterException;
import java.awt.print.PrinterJob;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.MessageFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.prefs.Preferences;

/**
 * 各種テキストファイル対応メモ帳アプリケーション (Windows メモ帳互換機能).
 *
 * <p>アプリのエントリーポイントおよび複数ウィンドウのライフサイクル管理を担当します。
 * 「新しいウィンドウ」機能で複数ウィンドウを開いた場合でも、最後の1つが閉じられるまで
 * アプリケーションが終了しないように開いているウィンドウを管理しています。</p>
 */
public class memo {
    /** 現在開いているメモ帳ウィンドウの一覧. */
    private static final List<NotepadFrame> OPEN_FRAMES = new ArrayList<>();

    /**
     * アプリケーションの起動エントリーポイント.
     *
     * @param args コマンドライン引数 (第1引数が指定された場合はそのファイルを開く)
     */
    public static void main(String[] args) {
        // OS標準の見た目 (Windows / macOS) に合わせるための Look & Feel 設定
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // 取得失敗時は Java 標準の Look & Feel (Metal) をそのまま使用
        }

        registerMacQuitHandler();

        // Swing の UI 操作は必ず Event Dispatch Thread (EDT) 上で実行する
        SwingUtilities.invokeLater(() -> {
            NotepadFrame frame = createNewWindow();
            // 起動引数にファイルパスが渡された場合はそのファイルを開く
            if (args != null && args.length > 0) {
                File initialFile = new File(args[0]);
                frame.openFileFromExternal(initialFile);
            }
        });
    }

    /**
     * macOS の Cmd+Q やアプリメニュー/Dock の「終了」時にも未保存確認を行うようハンドラを登録する.
     */
    private static void registerMacQuitHandler() {
        if (!Desktop.isDesktopSupported()) {
            return;
        }
        Desktop desktop = Desktop.getDesktop();
        if (!desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
            return;
        }
        desktop.setQuitHandler((QuitEvent e, QuitResponse response) -> {
            Runnable task = () -> handleAppQuit(response);
            if (SwingUtilities.isEventDispatchThread()) {
                task.run();
            } else {
                try {
                    SwingUtilities.invokeAndWait(task);
                } catch (Exception ex) {
                    response.cancelQuit();
                }
            }
        });
    }

    /** 開いている全ウィンドウについて未保存確認を行い、すべて承諾された場合のみ終了する. */
    private static void handleAppQuit(QuitResponse response) {
        List<NotepadFrame> snapshot;
        synchronized (OPEN_FRAMES) {
            snapshot = new ArrayList<>(OPEN_FRAMES);
        }
        for (NotepadFrame frame : snapshot) {
            if (!frame.attemptCloseForQuit()) {
                response.cancelQuit();
                return;
            }
        }
        response.performQuit();
    }

    /**
     * 新しいメモ帳ウィンドウを生成して表示する.
     *
     * @return 生成された {@link NotepadFrame} インスタンス
     */
    static NotepadFrame createNewWindow() {
        NotepadFrame frame = new NotepadFrame();
        synchronized (OPEN_FRAMES) {
            OPEN_FRAMES.add(frame);
        }
        frame.setVisible(true);
        return frame;
    }

    /**
     * ウィンドウを管理対象から外して破棄する.
     *
     * @param frame 閉じられるウィンドウ
     */
    static void removeWindow(NotepadFrame frame) {
        frame.dispose();
        synchronized (OPEN_FRAMES) {
            OPEN_FRAMES.remove(frame);
        }
    }

    /**
     * ウィンドウが閉じられた際の後処理.
     * 開いているウィンドウがすべて閉じられたら JVM を終了する.
     *
     * @param frame 閉じられるウィンドウ
     */
    static void onWindowClosed(NotepadFrame frame) {
        removeWindow(frame);
        boolean empty;
        synchronized (OPEN_FRAMES) {
            empty = OPEN_FRAMES.isEmpty();
        }
        if (empty) {
            System.exit(0);
        }
    }
}

/**
 * サポートする文字エンコーディング一覧と自動判別/変換ロジック.
 *
 * <p>Windows のメモ帳で扱われる主要な文字コード (UTF-8, UTF-8 BOM付き,
 * UTF-16 LE, UTF-16 BE, Shift_JIS/MS932) に対応しています。</p>
 */
enum TextEncoding {
    UTF8("UTF-8", StandardCharsets.UTF_8, new byte[0]),
    UTF8_BOM("UTF-8 (BOM付き)", StandardCharsets.UTF_8, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}),
    UTF16_LE("UTF-16 LE", StandardCharsets.UTF_16LE, new byte[]{(byte) 0xFF, (byte) 0xFE}),
    UTF16_BE("UTF-16 BE", StandardCharsets.UTF_16BE, new byte[]{(byte) 0xFE, (byte) 0xFF}),
    // Windows 日本語環境での「ANSI」は実質的に Microsoft 拡張 Shift_JIS (MS932) を指す
    SHIFT_JIS("ANSI (Shift_JIS)", Charset.forName("MS932"), new byte[0]);

    /** UI 上（ステータスバーや保存ダイアログ）に表示する名前. */
    final String displayName;
    /** 実際の文字列変換に使う Java の Charset. */
    final Charset charset;
    /** ファイル先頭に付与する BOM (Byte Order Mark) バイト列. 不要な場合は空配列. */
    final byte[] bom;

    TextEncoding(String displayName, Charset charset, byte[] bom) {
        this.displayName = displayName;
        this.charset = charset;
        this.bom = bom;
    }

    @Override
    public String toString() {
        // JComboBox などの UI コンポーネントでそのまま表示名が出るようにする
        return displayName;
    }

    /**
     * 文字列をこの文字コードのバイト配列へエンコードする（必要な場合は先頭に BOM を付加）.
     *
     * @param text 保存対象のテキスト
     * @return BOM + 本文バイト列
     * @throws IOException ストリーム書き込みエラー時
     */
    byte[] encode(String text) throws IOException {
        byte[] body = text.getBytes(charset);
        if (bom.length == 0) {
            return body;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(bom.length + body.length);
        out.write(bom);
        out.write(body);
        return out.toByteArray();
    }

    /**
     * 読み込んだ生バイト列から文字コードを自動判別してデコードする.
     *
     * <p>判定順序:
     * 1. UTF-8 BOM (EF BB BF)
     * 2. UTF-16 LE BOM (FF FE)
     * 3. UTF-16 BE BOM (FE FF)
     * 4. BOM が無い場合、厳密な UTF-8 として解釈できるか試みる
     * 5. 不正な UTF-8 バイト列が含まれる場合は Shift_JIS (MS932) として解釈する</p>
     *
     * @param raw ファイルから読み込んだ生バイト配列
     * @return デコード済み文字列と判別された文字コードのペア
     */
    static DecodedText decode(byte[] raw) {
        if (raw.length >= 3 && raw[0] == (byte) 0xEF && raw[1] == (byte) 0xBB && raw[2] == (byte) 0xBF) {
            return new DecodedText(new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8), UTF8_BOM);
        }
        if (raw.length >= 2 && raw[0] == (byte) 0xFF && raw[1] == (byte) 0xFE) {
            return new DecodedText(new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE), UTF16_LE);
        }
        if (raw.length >= 2 && raw[0] == (byte) 0xFE && raw[1] == (byte) 0xFF) {
            return new DecodedText(new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE), UTF16_BE);
        }

        // BOMなしの場合は厳密なUTF-8デコード（不正バイトで例外を出す設定）を試み、
        // 失敗したら日本の Windows 環境で一般的な Shift_JIS (MS932) にフォールバックする
        CharsetDecoder utf8Decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = utf8Decoder.decode(ByteBuffer.wrap(raw));
            return new DecodedText(decoded.toString(), UTF8);
        } catch (CharacterCodingException e) {
            return new DecodedText(new String(raw, SHIFT_JIS.charset), SHIFT_JIS);
        }
    }

    /** デコード結果（本文テキスト + 判別した文字コード）を保持する不変クラス. */
    static final class DecodedText {
        final String text;
        final TextEncoding encoding;

        DecodedText(String text, TextEncoding encoding) {
            this.text = text;
            this.encoding = encoding;
        }
    }
}

/**
 * 改行コード種別.
 *
 * <p>Swing の {@link JTextArea} は内部ドキュメントで改行を常に {@code \n} に統一して扱うため、
 * ファイル読込時に元の改行コードを記憶し、保存時にこの enum で元の改行コードへ復元します。</p>
 */
enum LineEnding {
    CRLF("Windows (CRLF)", "\r\n"),
    LF("Unix (LF)", "\n"),
    CR("Macintosh (CR)", "\r");

    /** ステータスバー等に表示する名称. */
    final String displayName;
    /** 実際の改行文字列. */
    final String sequence;

    LineEnding(String displayName, String sequence) {
        this.displayName = displayName;
        this.sequence = sequence;
    }

    @Override
    public String toString() {
        return displayName;
    }

    /**
     * テキスト内で最初に出現した改行文字から改行コード種別を推定する.
     * 改行が1つも含まれない場合は Windows 標準の CRLF を返す.
     *
     * @param text デコード直後のテキスト
     * @return 検出された改行コード種別
     */
    static LineEnding detect(String text) {
        int crlf = text.indexOf("\r\n");
        if (crlf >= 0) {
            return CRLF;
        }
        int lf = text.indexOf('\n');
        int cr = text.indexOf('\r');
        if (lf >= 0 && (cr < 0 || lf < cr)) {
            return LF;
        }
        if (cr >= 0) {
            return CR;
        }
        return CRLF;
    }

    /**
     * {@link JTextArea#getText()} から取得したテキスト（改行が \n に正規化済み）を、
     * この改行コード形式に変換して保存用文字列を返す.
     *
     * @param swingText JTextArea 内の文字列
     * @return 保存用に改行コードを置換した文字列
     */
    String formatForSave(String swingText) {
        if ("\n".equals(sequence)) {
            return swingText;
        }
        return swingText.replace("\n", sequence);
    }
}

/**
 * メインのメモ帳ウィンドウ.
 *
 * <p>Windows メモ帳に準拠したメニュー構成（ファイル・編集・書式・表示・ヘルプ）、
 * テキストエリア、ステータスバー、右クリックメニュー、ドラッグ＆ドロップ、
 * 印刷および検索/置換連携をすべて統括します。</p>
 */
class NotepadFrame extends JFrame {
    private static final String APP_TITLE = "メモ帳";
    private static final String DEFAULT_DOC_NAME = "無題";
    /** OS標準のメニューショートカット修飾キー（Windows/Linux: Ctrl, macOS: Command）. */
    private static final int SHORTCUT_MASK = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
    /** F5「日付と時刻」の挿入フォーマット（Windows 日本語版メモ帳形式: 例 22:30 2026/12/12）. */
    private static final DateTimeFormatter DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("H:mm yyyy/MM/dd");

    // Preferences（永続設定）の保存キー
    private static final String PREF_FONT_NAME = "fontName";
    private static final String PREF_FONT_STYLE = "fontStyle";
    private static final String PREF_FONT_SIZE = "fontSize";
    private static final String PREF_WORD_WRAP = "wordWrap";
    private static final String PREF_STATUS_BAR = "statusBar";
    private static final String PREF_WINDOW_WIDTH = "windowWidth";
    private static final String PREF_WINDOW_HEIGHT = "windowHeight";
    private static final String PREF_LAST_DIR = "lastDir";

    /** 次回起動時にもフォントやウィンドウサイズを引き継ぐための設定ストア. */
    private final Preferences prefs = Preferences.userNodeForPackage(NotepadFrame.class);

    // メイン UI コンポーネント
    private final JTextArea textArea;
    private final JScrollPane scrollPane;
    private final JPanel statusBar;
    private final JLabel statusPositionLabel;
    private final JLabel statusZoomLabel;
    private final JLabel statusLineEndingLabel;
    private final JLabel statusEncodingLabel;

    // 元に戻す / やり直し 管理
    private final UndoManager undoManager = new UndoManager();
    /** 「すべて置換」など複数箇所の変更を1回の Undo で戻せるようにまとめるための複合編集. */
    private CompoundEdit activeCompoundEdit;
    /** 新規作成やファイル読込時に setText() によって未保存フラグや Undo 履歴が汚れないようにするガード. */
    private boolean suppressDirtyTracking = false;

    // 編集中のドキュメント状態
    private File currentFile;
    private boolean isModified = false;
    private TextEncoding currentEncoding = TextEncoding.UTF8;
    private LineEnding currentLineEnding = LineEnding.CRLF;

    // 表示・書式・印刷設定
    private Font baseFont;
    private int zoomPercent = 100;
    private boolean wordWrapEnabled;
    private boolean statusBarVisible;
    private PageFormat pageFormat;

    // 検索・置換の状態保持（F3「次を検索」等で再利用するため）
    private FindReplaceDialog findReplaceDialog;
    private String lastSearchText = "";
    private boolean lastMatchCase = false;
    private boolean lastWrapAround = true;
    private boolean lastSearchDown = true;

    // メニューを開くタイミングで有効/無効を動的に切り替える項目への参照
    private JMenuItem undoItem;
    private JMenuItem redoItem;
    private JMenuItem cutItem;
    private JMenuItem copyItem;
    private JMenuItem pasteItem;
    private JMenuItem deleteItem;
    private JMenuItem findNextItem;
    private JMenuItem findPrevItem;
    private JCheckBoxMenuItem wordWrapMenuItem;
    private JCheckBoxMenuItem statusBarMenuItem;

    /**
     * メモ帳ウィンドウの初期化.
     * 設定の復元、UI コンポーネント構築、リスナー・ショートカット・DnD 設定を行います.
     */
    NotepadFrame() {
        loadPreferences();

        this.textArea = new JTextArea();
        this.textArea.setTabSize(4);
        this.textArea.setLineWrap(wordWrapEnabled);
        this.textArea.setWrapStyleWord(wordWrapEnabled);
        this.textArea.setBorder(new EmptyBorder(4, 6, 4, 6));
        applyZoomedFont();

        this.scrollPane = new JScrollPane(textArea);
        this.scrollPane.setBorder(BorderFactory.createEmptyBorder());
        this.scrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS);
        updateHorizontalScrollPolicy();

        // ステータスバー各セルの構築（右寄せで 行/列・倍率・改行コード・文字コード を配置）
        this.statusPositionLabel = createStatusCell("行 1, 列 1", 150);
        this.statusZoomLabel = createStatusCell("100%", 60);
        this.statusLineEndingLabel = createStatusCell(currentLineEnding.displayName, 130);
        this.statusEncodingLabel = createStatusCell(currentEncoding.displayName, 140);
        this.statusBar = buildStatusBar();
        this.statusBar.setVisible(statusBarVisible);

        setLayout(new BorderLayout());
        add(scrollPane, BorderLayout.CENTER);
        add(statusBar, BorderLayout.SOUTH);

        setJMenuBar(buildMenuBar());
        setupPopupMenu();
        setupListeners();
        setupZoomKeyBindings();
        setupDragAndDrop();

        // 閉じるボタン (×) 押下時は未保存確認を行うため、自動終了はせず windowClosing で制御する
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        int width = Math.max(400, prefs.getInt(PREF_WINDOW_WIDTH, 820));
        int height = Math.max(300, prefs.getInt(PREF_WINDOW_HEIGHT, 600));
        setSize(width, height);
        setLocationByPlatform(true);

        updateTitle();
        updateStatusBar();
    }

    /** 保存されたユーザー設定（フォント・折り返し・ステータスバー表示）を読み込む. */
    private void loadPreferences() {
        String defaultFontName = pickDefaultJapaneseFont();
        String fontName = prefs.get(PREF_FONT_NAME, defaultFontName);
        int fontStyle = prefs.getInt(PREF_FONT_STYLE, Font.PLAIN);
        int fontSize = Math.max(8, Math.min(72, prefs.getInt(PREF_FONT_SIZE, 14)));
        this.baseFont = new Font(fontName, fontStyle, fontSize);
        this.wordWrapEnabled = prefs.getBoolean(PREF_WORD_WRAP, false);
        this.statusBarVisible = prefs.getBoolean(PREF_STATUS_BAR, true);
    }

    /** 現在の設定とウィンドウサイズを Preferences に保存する. */
    private void savePreferences() {
        prefs.put(PREF_FONT_NAME, baseFont.getFamily());
        prefs.putInt(PREF_FONT_STYLE, baseFont.getStyle());
        prefs.putInt(PREF_FONT_SIZE, baseFont.getSize());
        prefs.putBoolean(PREF_WORD_WRAP, wordWrapEnabled);
        prefs.putBoolean(PREF_STATUS_BAR, statusBarVisible);
        prefs.putInt(PREF_WINDOW_WIDTH, getWidth());
        prefs.putInt(PREF_WINDOW_HEIGHT, getHeight());
    }

    /** OS にインストールされている中から日本語表示に適したデフォルトフォントを選ぶ. */
    private static String pickDefaultJapaneseFont() {
        List<String> preferred = Arrays.asList(
                "YuGothic", "Yu Gothic", "Hiragino Kaku Gothic ProN",
                "Meiryo", "MS Gothic", "Osaka", Font.MONOSPACED
        );
        String[] available = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
        List<String> availableList = Arrays.asList(available);
        for (String candidate : preferred) {
            if (availableList.contains(candidate)) {
                return candidate;
            }
        }
        return Font.MONOSPACED;
    }

    /** ステータスバー内の区切り線付きセルラベルを作成する. */
    private JLabel createStatusCell(String text, int minWidth) {
        JLabel label = new JLabel(text);
        label.setFont(label.getFont().deriveFont(12f));
        label.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 1, 0, 0, new Color(210, 210, 210)),
                new EmptyBorder(3, 10, 3, 10)
        ));
        label.setPreferredSize(new Dimension(minWidth, 24));
        return label;
    }

    /** 画面下部のステータスバー全体を構築する. */
    private JPanel buildStatusBar() {
        JPanel bar = new JPanel(new BorderLayout());
        bar.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, new Color(210, 210, 210)));

        JPanel rightCells = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        rightCells.setOpaque(false);
        rightCells.add(statusPositionLabel);
        rightCells.add(statusZoomLabel);
        rightCells.add(statusLineEndingLabel);
        rightCells.add(statusEncodingLabel);

        // ステータスバーの「改行コード」「文字コード」欄をクリックして直接切り替え可能にする
        statusLineEndingLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        statusLineEndingLabel.setToolTipText("クリックして改行コードを変更");
        statusLineEndingLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                showLineEndingPopup(statusLineEndingLabel, e.getX(), e.getY());
            }
        });

        statusEncodingLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        statusEncodingLabel.setToolTipText("クリックして保存時の文字コードを変更");
        statusEncodingLabel.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                showEncodingPopup(statusEncodingLabel, e.getX(), e.getY());
            }
        });

        bar.add(rightCells, BorderLayout.EAST);
        return bar;
    }

    /** 改行コード切り替え用のポップアップメニューを表示する. */
    private void showLineEndingPopup(Component invoker, int x, int y) {
        JPopupMenu popup = new JPopupMenu();
        for (LineEnding le : LineEnding.values()) {
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(le.displayName, le == currentLineEnding);
            item.addActionListener(e -> {
                if (currentLineEnding != le) {
                    currentLineEnding = le;
                    setModified(true);
                    updateStatusBar();
                }
            });
            popup.add(item);
        }
        popup.show(invoker, x, y);
    }

    /** 文字コード切り替え用のポップアップメニューを表示する. */
    private void showEncodingPopup(Component invoker, int x, int y) {
        JPopupMenu popup = new JPopupMenu();
        for (TextEncoding enc : TextEncoding.values()) {
            JRadioButtonMenuItem item = new JRadioButtonMenuItem(enc.displayName, enc == currentEncoding);
            item.addActionListener(e -> {
                if (currentEncoding != enc) {
                    currentEncoding = enc;
                    setModified(true);
                    updateStatusBar();
                }
            });
            popup.add(item);
        }
        popup.show(invoker, x, y);
    }

    /** Windows メモ帳と同じ5カテゴリ構成のメニューバーを構築する. */
    private JMenuBar buildMenuBar() {
        JMenuBar menuBar = new JMenuBar();
        menuBar.add(buildFileMenu());
        menuBar.add(buildEditMenu());
        menuBar.add(buildFormatMenu());
        menuBar.add(buildViewMenu());
        menuBar.add(buildHelpMenu());
        return menuBar;
    }

    /** 「ファイル(F)」メニューを構築する. */
    private JMenu buildFileMenu() {
        JMenu menu = new JMenu("ファイル(F)");
        menu.setMnemonic(KeyEvent.VK_F);

        JMenuItem newItem = createMenuItem("新規作成(N)", KeyEvent.VK_N, KeyStroke.getKeyStroke(KeyEvent.VK_N, SHORTCUT_MASK), e -> newFile());
        JMenuItem newWindowItem = createMenuItem("新しいウィンドウ(W)", KeyEvent.VK_W, KeyStroke.getKeyStroke(KeyEvent.VK_N, SHORTCUT_MASK | InputEvent.SHIFT_DOWN_MASK), e -> memo.createNewWindow());
        JMenuItem openItem = createMenuItem("開く(O)...", KeyEvent.VK_O, KeyStroke.getKeyStroke(KeyEvent.VK_O, SHORTCUT_MASK), e -> openFileDialog());
        JMenuItem saveItem = createMenuItem("上書き保存(S)", KeyEvent.VK_S, KeyStroke.getKeyStroke(KeyEvent.VK_S, SHORTCUT_MASK), e -> saveFile());
        JMenuItem saveAsItem = createMenuItem("名前を付けて保存(A)...", KeyEvent.VK_A, KeyStroke.getKeyStroke(KeyEvent.VK_S, SHORTCUT_MASK | InputEvent.SHIFT_DOWN_MASK), e -> saveFileAs());
        JMenuItem pageSetupItem = createMenuItem("ページ設定(U)...", KeyEvent.VK_U, null, e -> showPageSetup());
        JMenuItem printItem = createMenuItem("印刷(P)...", KeyEvent.VK_P, KeyStroke.getKeyStroke(KeyEvent.VK_P, SHORTCUT_MASK), e -> printDocument());
        JMenuItem closeWindowItem = createMenuItem("ウィンドウを閉じる(C)", KeyEvent.VK_C, KeyStroke.getKeyStroke(KeyEvent.VK_W, SHORTCUT_MASK), e -> attemptClose());
        JMenuItem exitItem = createMenuItem("メモ帳の終了(X)", KeyEvent.VK_X, null, e -> attemptClose());

        menu.add(newItem);
        menu.add(newWindowItem);
        menu.add(openItem);
        menu.add(saveItem);
        menu.add(saveAsItem);
        menu.addSeparator();
        menu.add(pageSetupItem);
        menu.add(printItem);
        menu.addSeparator();
        menu.add(closeWindowItem);
        menu.add(exitItem);
        return menu;
    }

    /** 「編集(E)」メニューを構築する. */
    private JMenu buildEditMenu() {
        JMenu menu = new JMenu("編集(E)");
        menu.setMnemonic(KeyEvent.VK_E);

        undoItem = createMenuItem("元に戻す(U)", KeyEvent.VK_U, KeyStroke.getKeyStroke(KeyEvent.VK_Z, SHORTCUT_MASK), e -> performUndo());
        redoItem = createMenuItem("やり直し(Y)", KeyEvent.VK_Y, KeyStroke.getKeyStroke(KeyEvent.VK_Y, SHORTCUT_MASK), e -> performRedo());
        cutItem = createMenuItem("切り取り(T)", KeyEvent.VK_T, KeyStroke.getKeyStroke(KeyEvent.VK_X, SHORTCUT_MASK), e -> textArea.cut());
        copyItem = createMenuItem("コピー(C)", KeyEvent.VK_C, KeyStroke.getKeyStroke(KeyEvent.VK_C, SHORTCUT_MASK), e -> textArea.copy());
        pasteItem = createMenuItem("貼り付け(P)", KeyEvent.VK_P, KeyStroke.getKeyStroke(KeyEvent.VK_V, SHORTCUT_MASK), e -> textArea.paste());
        deleteItem = createMenuItem("削除(L)", KeyEvent.VK_L, KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), e -> deleteSelection());

        JMenuItem findItem = createMenuItem("検索(F)...", KeyEvent.VK_F, KeyStroke.getKeyStroke(KeyEvent.VK_F, SHORTCUT_MASK), e -> showFindDialog(false));
        findNextItem = createMenuItem("次を検索(N)", KeyEvent.VK_N, KeyStroke.getKeyStroke(KeyEvent.VK_F3, 0), e -> findNext(true));
        findPrevItem = createMenuItem("前を検索(V)", KeyEvent.VK_V, KeyStroke.getKeyStroke(KeyEvent.VK_F3, InputEvent.SHIFT_DOWN_MASK), e -> findNext(false));
        JMenuItem replaceItem = createMenuItem("置換(R)...", KeyEvent.VK_R, KeyStroke.getKeyStroke(KeyEvent.VK_H, SHORTCUT_MASK), e -> showFindDialog(true));
        JMenuItem goToItem = createMenuItem("行へ移動(G)...", KeyEvent.VK_G, KeyStroke.getKeyStroke(KeyEvent.VK_G, SHORTCUT_MASK), e -> showGoToLineDialog());
        JMenuItem selectAllItem = createMenuItem("すべて選択(A)", KeyEvent.VK_A, KeyStroke.getKeyStroke(KeyEvent.VK_A, SHORTCUT_MASK), e -> textArea.selectAll());
        JMenuItem dateTimeItem = createMenuItem("日付と時刻(D)", KeyEvent.VK_D, KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), e -> insertDateTime());

        menu.add(undoItem);
        menu.add(redoItem);
        menu.addSeparator();
        menu.add(cutItem);
        menu.add(copyItem);
        menu.add(pasteItem);
        menu.add(deleteItem);
        menu.addSeparator();
        menu.add(findItem);
        menu.add(findNextItem);
        menu.add(findPrevItem);
        menu.add(replaceItem);
        menu.add(goToItem);
        menu.addSeparator();
        menu.add(selectAllItem);
        menu.add(dateTimeItem);

        // メニューが開かれた瞬間に選択状態・クリップボード・Undo 可否に応じて項目の有効/無効を更新する
        menu.addMenuListener(new MenuListener() {
            @Override
            public void menuSelected(MenuEvent e) {
                refreshEditMenuStates();
            }

            @Override
            public void menuDeselected(MenuEvent e) {
            }

            @Override
            public void menuCanceled(MenuEvent e) {
            }
        });
        return menu;
    }

    /** 「書式(O)」メニューを構築する. */
    private JMenu buildFormatMenu() {
        JMenu menu = new JMenu("書式(O)");
        menu.setMnemonic(KeyEvent.VK_O);

        wordWrapMenuItem = new JCheckBoxMenuItem("右端で折り返す(W)", wordWrapEnabled);
        wordWrapMenuItem.setMnemonic(KeyEvent.VK_W);
        wordWrapMenuItem.addActionListener(e -> toggleWordWrap(wordWrapMenuItem.isSelected()));

        JMenuItem fontItem = createMenuItem("フォント(F)...", KeyEvent.VK_F, null, e -> showFontDialog());

        menu.add(wordWrapMenuItem);
        menu.add(fontItem);
        return menu;
    }

    /** 「表示(V)」メニューを構築する. */
    private JMenu buildViewMenu() {
        JMenu menu = new JMenu("表示(V)");
        menu.setMnemonic(KeyEvent.VK_V);

        JMenu zoomMenu = new JMenu("ズーム(Z)");
        zoomMenu.setMnemonic(KeyEvent.VK_Z);
        zoomMenu.add(createMenuItem("拡大(I)", KeyEvent.VK_I, KeyStroke.getKeyStroke(KeyEvent.VK_PLUS, SHORTCUT_MASK), e -> changeZoom(10)));
        zoomMenu.add(createMenuItem("縮小(O)", KeyEvent.VK_O, KeyStroke.getKeyStroke(KeyEvent.VK_MINUS, SHORTCUT_MASK), e -> changeZoom(-10)));
        zoomMenu.add(createMenuItem("既定の倍率に戻す(R)", KeyEvent.VK_R, KeyStroke.getKeyStroke(KeyEvent.VK_0, SHORTCUT_MASK), e -> resetZoom()));

        statusBarMenuItem = new JCheckBoxMenuItem("ステータス バー(S)", statusBarVisible);
        statusBarMenuItem.setMnemonic(KeyEvent.VK_S);
        statusBarMenuItem.addActionListener(e -> toggleStatusBar(statusBarMenuItem.isSelected()));

        menu.add(zoomMenu);
        menu.add(statusBarMenuItem);
        return menu;
    }

    /** 「ヘルプ(H)」メニューを構築する. */
    private JMenu buildHelpMenu() {
        JMenu menu = new JMenu("ヘルプ(H)");
        menu.setMnemonic(KeyEvent.VK_H);
        menu.add(createMenuItem("バージョン情報(A)", KeyEvent.VK_A, null, e -> showAboutDialog()));
        return menu;
    }

    /** メニュー項目生成用の共通ヘルパー. */
    private JMenuItem createMenuItem(String text, int mnemonic, KeyStroke accelerator, java.awt.event.ActionListener action) {
        JMenuItem item = new JMenuItem(text, mnemonic);
        if (accelerator != null) {
            item.setAccelerator(accelerator);
        }
        item.addActionListener(action);
        return item;
    }

    /** テキストエリア上の右クリックコンテキストメニューを構築する. */
    private void setupPopupMenu() {
        JPopupMenu popup = new JPopupMenu();
        JMenuItem pUndo = new JMenuItem("元に戻す(U)");
        pUndo.addActionListener(e -> performUndo());
        JMenuItem pCut = new JMenuItem("切り取り(T)");
        pCut.addActionListener(e -> textArea.cut());
        JMenuItem pCopy = new JMenuItem("コピー(C)");
        pCopy.addActionListener(e -> textArea.copy());
        JMenuItem pPaste = new JMenuItem("貼り付け(P)");
        pPaste.addActionListener(e -> textArea.paste());
        JMenuItem pDelete = new JMenuItem("削除(D)");
        pDelete.addActionListener(e -> deleteSelection());
        JMenuItem pSelectAll = new JMenuItem("すべて選択(A)");
        pSelectAll.addActionListener(e -> textArea.selectAll());

        popup.add(pUndo);
        popup.addSeparator();
        popup.add(pCut);
        popup.add(pCopy);
        popup.add(pPaste);
        popup.add(pDelete);
        popup.addSeparator();
        popup.add(pSelectAll);

        textArea.addMouseListener(new MouseAdapter() {
            // OS によってポップアップトリガーが mousePressed / mouseReleased のどちらで発火するか異なるため両方を監視する
            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowPopup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowPopup(e);
            }

            private void maybeShowPopup(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    boolean hasSelection = textArea.getSelectionStart() != textArea.getSelectionEnd();
                    pUndo.setEnabled(undoManager.canUndo());
                    pCut.setEnabled(hasSelection);
                    pCopy.setEnabled(hasSelection);
                    pDelete.setEnabled(hasSelection);
                    pPaste.setEnabled(hasClipboardText());
                    pSelectAll.setEnabled(!textArea.getText().isEmpty());
                    popup.show(e.getComponent(), e.getX(), e.getY());
                }
            }
        });
    }

    /** ドキュメント変更・Undo・カーソル移動・ウィンドウ終了のリスナーを登録する. */
    private void setupListeners() {
        // Undo 履歴の収集（プログラム内部からの一括セット時は記録しない）
        textArea.getDocument().addUndoableEditListener(e -> {
            if (suppressDirtyTracking) {
                return;
            }
            UndoableEdit edit = e.getEdit();
            if (activeCompoundEdit != null) {
                // 「すべて置換」実行中は 1 つの CompoundEdit にまとめる
                activeCompoundEdit.addEdit(edit);
            } else {
                undoManager.addEdit(edit);
            }
        });

        // 文字の挿入・削除・変更を検知して未保存フラグとステータスバーを更新
        textArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                onDocumentChanged();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                onDocumentChanged();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                onDocumentChanged();
            }
        });

        // カーソル移動時にステータスバーの「行・列」表示をリアルタイム更新
        textArea.addCaretListener(new CaretListener() {
            @Override
            public void caretUpdate(CaretEvent e) {
                updateStatusBar();
            }
        });

        // 閉じるボタンクリック時は保存確認ダイアログを挟む
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                attemptClose();
            }
        });
    }

    /** ズームややり直し（Cmd/Ctrl+Shift+Z）用の追加キーバインドを設定する. */
    private void setupZoomKeyBindings() {
        InputMap inputMap = textArea.getInputMap(JComponent.WHEN_FOCUSED);
        ActionMap actionMap = textArea.getActionMap();

        // キーボード配列差で「=」やテンキー「+」「-」「0」が押されるケースにも対応
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, SHORTCUT_MASK), "notepad-zoom-in");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, SHORTCUT_MASK | InputEvent.SHIFT_DOWN_MASK), "notepad-zoom-in");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ADD, SHORTCUT_MASK), "notepad-zoom-in");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SUBTRACT, SHORTCUT_MASK), "notepad-zoom-out");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_NUMPAD0, SHORTCUT_MASK), "notepad-zoom-reset");
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, SHORTCUT_MASK | InputEvent.SHIFT_DOWN_MASK), "notepad-redo");

        actionMap.put("notepad-zoom-in", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                changeZoom(10);
            }
        });
        actionMap.put("notepad-zoom-out", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                changeZoom(-10);
            }
        });
        actionMap.put("notepad-zoom-reset", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                resetZoom();
            }
        });
        actionMap.put("notepad-redo", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                performRedo();
            }
        });
    }

    /** ファイルのドラッグ＆ドロップ受付設定（拡張子を問わず開く）. */
    private void setupDragAndDrop() {
        new DropTarget(textArea, new DropTargetAdapter() {
            @Override
            @SuppressWarnings("unchecked")
            public void drop(DropTargetDropEvent dtde) {
                try {
                    Transferable tr = dtde.getTransferable();
                    if (tr.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        dtde.acceptDrop(DnDConstants.ACTION_COPY);
                        List<File> files = (List<File>) tr.getTransferData(DataFlavor.javaFileListFlavor);
                        if (!files.isEmpty()) {
                            // 複数ドロップ時は先頭の1ファイルを開く
                            openFileFromExternal(files.get(0));
                        }
                        dtde.dropComplete(true);
                    } else {
                        dtde.rejectDrop();
                    }
                } catch (Exception ex) {
                    dtde.rejectDrop();
                    showError("ドロップされたファイルの読み込みに失敗しました:\n" + ex.getMessage());
                }
            }
        });
    }

    /** ドキュメント内容が変化した際の共通ハンドラ. */
    private void onDocumentChanged() {
        if (!suppressDirtyTracking) {
            setModified(true);
        }
        updateStatusBar();
    }

    /** 未保存フラグを更新し、変化があればタイトルバーの「*」表示と macOS の変更マークを切り替える. */
    private void setModified(boolean modified) {
        if (this.isModified != modified) {
            this.isModified = modified;
            getRootPane().putClientProperty("Window.documentModified", modified);
            updateTitle();
        }
    }

    /** ウィンドウタイトルを「[*]ファイル名 - メモ帳」形式で更新する. */
    private void updateTitle() {
        String name = (currentFile != null) ? currentFile.getName() : DEFAULT_DOC_NAME;
        String prefix = isModified ? "*" : "";
        setTitle(prefix + name + " - " + APP_TITLE);
    }

    /** ステータスバー（行/列・ズーム倍率・改行コード・文字コード）を最新状態に更新する. */
    private void updateStatusBar() {
        if (!statusBarVisible) {
            return;
        }
        int caretPos = textArea.getCaretPosition();
        int line = 1;
        int col = 1;
        try {
            // getLineOfOffset / getLineStartOffset は 0 始まりのため +1 して表示する
            int zeroLine = textArea.getLineOfOffset(caretPos);
            line = zeroLine + 1;
            col = caretPos - textArea.getLineStartOffset(zeroLine) + 1;
        } catch (BadLocationException ignored) {
            // 計算不能時は 1 行 1 列を表示
        }
        statusPositionLabel.setText("行 " + line + ", 列 " + col);
        statusZoomLabel.setText(zoomPercent + "%");
        statusLineEndingLabel.setText(currentLineEnding.displayName);
        statusEncodingLabel.setText(currentEncoding.displayName);
    }

    /** 「編集」メニュー内の各項目について現在の利用可否を更新する. */
    private void refreshEditMenuStates() {
        boolean hasSelection = textArea.getSelectionStart() != textArea.getSelectionEnd();
        undoItem.setEnabled(undoManager.canUndo());
        redoItem.setEnabled(undoManager.canRedo());
        cutItem.setEnabled(hasSelection);
        copyItem.setEnabled(hasSelection);
        deleteItem.setEnabled(hasSelection);
        pasteItem.setEnabled(hasClipboardText());
        boolean hasText = !textArea.getText().isEmpty();
        findNextItem.setEnabled(hasText);
        findPrevItem.setEnabled(hasText);
    }

    /** システムクリップボードに貼り付け可能な文字列が存在するか確認する. */
    private boolean hasClipboardText() {
        try {
            Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            return t != null && t.isDataFlavorSupported(DataFlavor.stringFlavor);
        } catch (Exception e) {
            return false;
        }
    }

    // --- ファイル操作 (全拡張子対応) ---

    /**
     * すべてのファイル形式および {@code *.txt} フィルタを選択可能な {@link JFileChooser} を生成する.
     * 初期状態では「すべてのファイル」を選択状態にし、{@code .md} や {@code .html} などもそのまま開ける・保存できるようにする.
     *
     * @param includeEncodingAccessory 保存時に文字コード選択欄を右側に付与する場合は true
     * @return 設定済み JFileChooser
     */
    private JFileChooser createFileChooser(boolean includeEncodingAccessory) {
        JFileChooser chooser = new JFileChooser();
        String lastDir = prefs.get(PREF_LAST_DIR, null);
        if (lastDir != null) {
            File dir = new File(lastDir);
            if (dir.isDirectory()) {
                chooser.setCurrentDirectory(dir);
            }
        }
        chooser.setAcceptAllFileFilterUsed(true);
        chooser.addChoosableFileFilter(new FileNameExtensionFilter("テキスト文書 (*.txt)", "txt"));
        chooser.setFileFilter(chooser.getAcceptAllFileFilter());

        if (includeEncodingAccessory) {
            JPanel accessory = new JPanel(new BorderLayout(4, 4));
            accessory.setBorder(new EmptyBorder(6, 10, 6, 6));
            JLabel label = new JLabel("文字コード:");
            JComboBox<TextEncoding> combo = new JComboBox<>(TextEncoding.values());
            combo.setSelectedItem(currentEncoding);
            combo.addActionListener(e -> {
                TextEncoding selected = (TextEncoding) combo.getSelectedItem();
                if (selected != null) {
                    currentEncoding = selected;
                }
            });
            JPanel inner = new JPanel(new BorderLayout(4, 4));
            inner.add(label, BorderLayout.NORTH);
            inner.add(combo, BorderLayout.CENTER);
            accessory.add(inner, BorderLayout.NORTH);
            chooser.setAccessory(accessory);
        }
        return chooser;
    }

    /**
     * 未保存の変更がある場合、ユーザーに保存可否を確認する.
     *
     * @return 次の操作（新規作成・開く・終了）を続行してよい場合は true、キャンセル時は false
     */
    private boolean confirmSaveIfNeeded() {
        if (!isModified) {
            return true;
        }
        String targetName = (currentFile != null) ? currentFile.getName() : DEFAULT_DOC_NAME;
        Object[] options = {"保存する(S)", "保存しない(N)", "キャンセル"};
        int choice = JOptionPane.showOptionDialog(
                this,
                "「" + targetName + "」への変更内容を保存しますか？",
                APP_TITLE,
                JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null,
                options,
                options[0]
        );
        if (choice == 0) {
            return saveFile();
        }
        return choice == 1;
    }

    /** 新規ドキュメントを作成する（未保存確認あり）. */
    private void newFile() {
        if (!confirmSaveIfNeeded()) {
            return;
        }
        suppressDirtyTracking = true;
        try {
            textArea.setText("");
            undoManager.discardAllEdits();
        } finally {
            suppressDirtyTracking = false;
        }
        currentFile = null;
        currentEncoding = TextEncoding.UTF8;
        currentLineEnding = LineEnding.CRLF;
        setModified(false);
        updateTitle();
        updateStatusBar();
    }

    /** 「開く」ダイアログを表示し、選択されたファイルを読み込む. */
    private void openFileDialog() {
        if (!confirmSaveIfNeeded()) {
            return;
        }
        JFileChooser chooser = createFileChooser(false);
        chooser.setDialogTitle("開く");
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File selected = chooser.getSelectedFile();
            if (selected.getParentFile() != null) {
                prefs.put(PREF_LAST_DIR, selected.getParentFile().getAbsolutePath());
            }
            loadFile(selected);
        }
    }

    /**
     * ドラッグ＆ドロップや起動引数など外部から渡されたファイルを開く.
     *
     * @param file 開く対象のファイル
     */
    void openFileFromExternal(File file) {
        if (!confirmSaveIfNeeded()) {
            return;
        }
        loadFile(file);
    }

    /**
     * 指定されたファイルを読み込み、文字コード・改行コードを自動判別して表示する.
     * 拡張子による制限は行わず、任意のファイルを開けるようにする.
     */
    private void loadFile(File file) {
        if (file == null || !file.exists() || !file.isFile()) {
            showError("ファイルが見つかりません:\n" + (file != null ? file.getAbsolutePath() : ""));
            return;
        }
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            TextEncoding.DecodedText decoded = TextEncoding.decode(bytes);
            LineEnding detectedEnding = LineEnding.detect(decoded.text);
            // Swing の JTextArea 内部では改行を \n のみに統一しておく
            String normalizedForSwing = decoded.text.replace("\r\n", "\n").replace("\r", "\n");

            suppressDirtyTracking = true;
            try {
                textArea.setText(normalizedForSwing);
                textArea.setCaretPosition(0);
                undoManager.discardAllEdits();
            } finally {
                suppressDirtyTracking = false;
            }

            currentFile = file;
            currentEncoding = decoded.encoding;
            currentLineEnding = detectedEnding;
            setModified(false);
            updateTitle();
            updateStatusBar();
        } catch (IOException ex) {
            showError("ファイルを読み込めませんでした:\n" + ex.getMessage());
        }
    }

    /** 上書き保存を実行する（新規ファイルの場合は「名前を付けて保存」へ進む）. */
    private boolean saveFile() {
        if (currentFile == null) {
            return saveFileAs();
        }
        return writeToFile(currentFile);
    }

    /** 「名前を付けて保存」ダイアログを表示し、指定されたファイル名（任意の拡張子）で保存する. */
    private boolean saveFileAs() {
        JFileChooser chooser = createFileChooser(true);
        chooser.setDialogTitle("名前を付けて保存");
        if (currentFile != null) {
            chooser.setSelectedFile(currentFile);
        } else {
            chooser.setSelectedFile(new File("無題.txt"));
        }

        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return false;
        }

        File target = resolveSaveTarget(chooser);
        if (target.getParentFile() != null) {
            prefs.put(PREF_LAST_DIR, target.getParentFile().getAbsolutePath());
        }

        if (target.exists() && !target.equals(currentFile)) {
            int overwrite = JOptionPane.showConfirmDialog(
                    this,
                    target.getName() + " は既に存在します。\n上書きしますか？",
                    "名前を付けて保存の確認",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );
            if (overwrite != JOptionPane.YES_OPTION) {
                return false;
            }
        }
        return writeToFile(target);
    }

    /**
     * 保存先ファイルを確定する.
     * 「テキスト文書 (*.txt)」フィルタが明示選択されており、かつ拡張子（"."）が無い場合のみ {@code .txt} を補完し、
     * それ以外はユーザーが指定した拡張子（{@code .md}, {@code .html}, 拡張子なし等）をそのまま使用する.
     */
    private static File resolveSaveTarget(JFileChooser chooser) {
        File selected = chooser.getSelectedFile();
        if (chooser.getFileFilter() instanceof FileNameExtensionFilter
                && !selected.getName().contains(".")) {
            return new File(selected.getParentFile(), selected.getName() + ".txt");
        }
        return selected;
    }

    /** 現在の改行コード・文字コードで指定ファイルへ書き込む. */
    private boolean writeToFile(File file) {
        try {
            String content = currentLineEnding.formatForSave(textArea.getText());
            byte[] encoded = currentEncoding.encode(content);
            Files.write(file.toPath(), encoded);
            currentFile = file;
            setModified(false);
            updateTitle();
            updateStatusBar();
            return true;
        } catch (IOException ex) {
            showError("ファイルを保存できませんでした:\n" + ex.getMessage());
            return false;
        }
    }

    // --- 印刷 ---

    /** ページ設定ダイアログを開き、用紙サイズ・余白・向きを保持する. */
    private void showPageSetup() {
        PrinterJob job = PrinterJob.getPrinterJob();
        if (pageFormat == null) {
            pageFormat = job.defaultPage();
        }
        pageFormat = job.pageDialog(pageFormat);
    }

    /** ヘッダ（ファイル名）・フッタ（ページ番号）付きでドキュメントを印刷する. */
    private void printDocument() {
        PrinterJob job = PrinterJob.getPrinterJob();
        if (pageFormat == null) {
            pageFormat = job.defaultPage();
        }
        String docTitle = (currentFile != null) ? currentFile.getName() : DEFAULT_DOC_NAME;
        MessageFormat header = new MessageFormat(docTitle);
        MessageFormat footer = new MessageFormat("- {0} -");
        Printable printable = textArea.getPrintable(header, footer);
        job.setJobName(docTitle);
        job.setPrintable(printable, pageFormat);

        HashPrintRequestAttributeSet attrs = new HashPrintRequestAttributeSet();
        if (job.printDialog(attrs)) {
            try {
                job.print(attrs);
            } catch (PrinterException ex) {
                showError("印刷中にエラーが発生しました:\n" + ex.getMessage());
            }
        }
    }

    // --- 編集操作 ---

    /** 直前の編集を取り消す（元に戻す）. */
    private void performUndo() {
        if (undoManager.canUndo()) {
            try {
                undoManager.undo();
            } catch (CannotUndoException ignored) {
            }
        }
    }

    /** 取り消した編集をやり直す. */
    private void performRedo() {
        if (undoManager.canRedo()) {
            try {
                undoManager.redo();
            } catch (CannotRedoException ignored) {
            }
        }
    }

    /** 選択範囲のテキストを削除する. */
    private void deleteSelection() {
        int start = textArea.getSelectionStart();
        int end = textArea.getSelectionEnd();
        if (start != end) {
            textArea.replaceRange("", start, end);
        }
    }

    /** カーソル位置に現在の日時（または選択範囲を上書き）を挿入する. */
    private void insertDateTime() {
        String stamp = LocalDateTime.now().format(DATE_TIME_FORMAT);
        textArea.replaceSelection(stamp);
    }

    // --- 検索・置換・行移動 ---

    /**
     * モードレスの検索・置換ダイアログを表示する.
     * エディタで1行以内の文字列が選択されていれば検索欄へ初期入力する.
     *
     * @param replaceMode 置換モードで開く場合は true、検索のみの場合は false
     */
    private void showFindDialog(boolean replaceMode) {
        if (findReplaceDialog == null) {
            findReplaceDialog = new FindReplaceDialog(this);
        }
        String selected = textArea.getSelectedText();
        if (selected != null && !selected.isEmpty() && !selected.contains("\n")) {
            findReplaceDialog.setSearchText(selected);
        } else if (!lastSearchText.isEmpty()) {
            findReplaceDialog.setSearchText(lastSearchText);
        }
        findReplaceDialog.setReplaceMode(replaceMode);
        findReplaceDialog.setSearchOptions(lastMatchCase, lastWrapAround, lastSearchDown);
        findReplaceDialog.setVisible(true);
        findReplaceDialog.toFront();
    }

    /** 直近の検索条件を記憶する（F3 / Shift+F3 で再利用するため）. */
    void updateSearchSettings(String query, boolean matchCase, boolean wrapAround, boolean searchDown) {
        this.lastSearchText = query;
        this.lastMatchCase = matchCase;
        this.lastWrapAround = wrapAround;
        this.lastSearchDown = searchDown;
    }

    /** F3 / Shift+F3 で次・前の一致箇所を検索する. 未入力時は検索ダイアログを開く. */
    private void findNext(boolean down) {
        if (lastSearchText == null || lastSearchText.isEmpty()) {
            showFindDialog(false);
            return;
        }
        findAndSelect(lastSearchText, lastMatchCase, lastWrapAround, down, true);
    }

    /**
     * 指定条件でテキストを検索し、見つかった箇所を選択状態にする.
     *
     * @param query             検索文字列
     * @param matchCase         大文字・小文字を区別するか
     * @param wrapAround        末尾/先頭に達したら反対側から折り返して検索するか
     * @param down              下方向へ検索する場合は true、上方向は false
     * @param showNotFoundAlert 見つからない場合にダイアログ通知するか
     * @return 1件でも見つかった場合は true
     */
    boolean findAndSelect(String query, boolean matchCase, boolean wrapAround, boolean down, boolean showNotFoundAlert) {
        if (query == null || query.isEmpty()) {
            return false;
        }
        updateSearchSettings(query, matchCase, wrapAround, down);

        String content = textArea.getText();
        String haystack = matchCase ? content : content.toLowerCase(Locale.ROOT);
        String needle = matchCase ? query : query.toLowerCase(Locale.ROOT);

        int matchIndex = -1;
        if (down) {
            int fromIndex = Math.max(textArea.getSelectionStart(), textArea.getSelectionEnd());
            matchIndex = haystack.indexOf(needle, fromIndex);
            if (matchIndex < 0 && wrapAround && fromIndex > 0) {
                // 文末まで見つからなければ先頭 (0) から再検索
                matchIndex = haystack.indexOf(needle, 0);
            }
        } else {
            int fromIndex = Math.min(textArea.getSelectionStart(), textArea.getSelectionEnd()) - 1;
            if (fromIndex >= 0) {
                matchIndex = haystack.lastIndexOf(needle, fromIndex);
            }
            if (matchIndex < 0 && wrapAround) {
                // 文頭まで見つからなければ末尾から逆方向へ再検索
                matchIndex = haystack.lastIndexOf(needle);
            }
        }

        if (matchIndex >= 0) {
            textArea.select(matchIndex, matchIndex + query.length());
            // モードレスダイアログにフォーカスがある間もテキストエリア側のハイライトを表示し続ける
            textArea.getCaret().setSelectionVisible(true);
            return true;
        }

        if (showNotFoundAlert) {
            JOptionPane.showMessageDialog(
                    (findReplaceDialog != null && findReplaceDialog.isVisible()) ? findReplaceDialog : this,
                    "\"" + query + "\" が見つかりません。",
                    APP_TITLE,
                    JOptionPane.INFORMATION_MESSAGE
            );
        }
        return false;
    }

    /**
     * 現在選択中の文字列が検索語と一致していれば置換し、その後次の一致箇所を検索する.
     * 一致していない場合は置換せず次を検索して選択する（Windows メモ帳と同じ挙動）.
     */
    void replaceCurrentOrFindNext(String query, String replacement, boolean matchCase, boolean wrapAround) {
        if (query == null || query.isEmpty()) {
            return;
        }
        String selected = textArea.getSelectedText();
        boolean matchesCurrent = selected != null && (matchCase
                ? selected.equals(query)
                : selected.equalsIgnoreCase(query));

        if (matchesCurrent) {
            textArea.replaceSelection(replacement);
        }
        findAndSelect(query, matchCase, wrapAround, true, true);
    }

    /**
     * 一致する箇所をすべて一括置換する.
     * オフセットずれ防止のため末尾側から置換し、1回の Undo で元に戻せるようまとめる.
     *
     * @return 置換した件数
     */
    int replaceAll(String query, String replacement, boolean matchCase) {
        if (query == null || query.isEmpty()) {
            return 0;
        }
        String content = textArea.getText();
        String haystack = matchCase ? content : content.toLowerCase(Locale.ROOT);
        String needle = matchCase ? query : query.toLowerCase(Locale.ROOT);

        List<Integer> positions = new ArrayList<>();
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            positions.add(index);
            index += needle.length();
        }
        if (positions.isEmpty()) {
            return 0;
        }

        activeCompoundEdit = new CompoundEdit();
        try {
            // 前方から置換すると後ろの一致インデックスがずれるため、必ず後ろから置換する
            for (int i = positions.size() - 1; i >= 0; i--) {
                int pos = positions.get(i);
                textArea.replaceRange(replacement, pos, pos + query.length());
            }
        } finally {
            activeCompoundEdit.end();
            undoManager.addEdit(activeCompoundEdit);
            activeCompoundEdit = null;
        }
        return positions.size();
    }

    /** 「指定行へ移動」ダイアログを開き、入力された論理行の先頭へカーソルを移動する. */
    private void showGoToLineDialog() {
        int currentLine = 1;
        try {
            currentLine = textArea.getLineOfOffset(textArea.getCaretPosition()) + 1;
        } catch (BadLocationException ignored) {
        }
        GoToLineDialog dialog = new GoToLineDialog(this, currentLine, textArea.getLineCount());
        dialog.setVisible(true);
        Integer targetLine = dialog.getTargetLine();
        if (targetLine != null) {
            try {
                int offset = textArea.getLineStartOffset(targetLine - 1);
                textArea.setCaretPosition(offset);
                textArea.requestFocusInWindow();
            } catch (BadLocationException ignored) {
            }
        }
    }

    // --- 書式・表示 ---

    /** 「右端で折り返す」の有効/無効を切り替え、設定を保存する. */
    private void toggleWordWrap(boolean enabled) {
        this.wordWrapEnabled = enabled;
        textArea.setLineWrap(enabled);
        textArea.setWrapStyleWord(enabled);
        updateHorizontalScrollPolicy();
        savePreferences();
    }

    /** 折り返しの状態に応じて水平スクロールバーの表示ポリシーを切り替える. */
    private void updateHorizontalScrollPolicy() {
        scrollPane.setHorizontalScrollBarPolicy(
                wordWrapEnabled
                        ? ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                        : ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        );
    }

    /** ステータスバーの表示/非表示を切り替え、設定を保存する. */
    private void toggleStatusBar(boolean visible) {
        this.statusBarVisible = visible;
        statusBar.setVisible(visible);
        updateStatusBar();
        savePreferences();
    }

    /** フォント選択ダイアログを表示し、確定されたフォントを適用・保存する. */
    private void showFontDialog() {
        FontChooserDialog dialog = new FontChooserDialog(this, baseFont);
        dialog.setVisible(true);
        Font chosen = dialog.getSelectedFont();
        if (chosen != null) {
            this.baseFont = chosen;
            applyZoomedFont();
            savePreferences();
        }
    }

    /** 表示倍率を 10%〜500% の範囲で増減する. */
    private void changeZoom(int delta) {
        int next = Math.max(10, Math.min(500, zoomPercent + delta));
        if (next != zoomPercent) {
            zoomPercent = next;
            applyZoomedFont();
            updateStatusBar();
        }
    }

    /** 表示倍率を 100% にリセットする. */
    private void resetZoom() {
        if (zoomPercent != 100) {
            zoomPercent = 100;
            applyZoomedFont();
            updateStatusBar();
        }
    }

    /** 基準フォントサイズに現在のズーム倍率を掛け合わせたフォントをテキストエリアへ反映する. */
    private void applyZoomedFont() {
        float scaledSize = Math.max(6f, baseFont.getSize2D() * (zoomPercent / 100.0f));
        textArea.setFont(baseFont.deriveFont(scaledSize));
    }

    /** バージョン情報ダイアログを表示する. */
    private void showAboutDialog() {
        JOptionPane.showMessageDialog(
                this,
                "メモ帳 (Java版)\n"
                        + "各種テキストファイル対応エディタ\n\n"
                        + "対応文字コード: UTF-8 / UTF-8 (BOM) / UTF-16 LE / UTF-16 BE / Shift_JIS\n"
                        + "Java Runtime: " + System.getProperty("java.version"),
                "メモ帳のバージョン情報",
                JOptionPane.INFORMATION_MESSAGE
        );
    }

    /** ウィンドウを閉じる前の保存確認・設定保存・リソース解放を行う. */
    private void attemptClose() {
        if (confirmSaveIfNeeded()) {
            closeFrameResources();
            memo.onWindowClosed(this);
        }
    }

    /** アプリ全体の終了要求（Cmd+Q 等）に対してウィンドウ単位の保存確認・終了処理を行う. */
    boolean attemptCloseForQuit() {
        if ((getExtendedState() & Frame.ICONIFIED) != 0) {
            setExtendedState(Frame.NORMAL);
        }
        toFront();
        if (!confirmSaveIfNeeded()) {
            return false;
        }
        closeFrameResources();
        memo.removeWindow(this);
        return true;
    }

    /** 設定保存および検索/置換ダイアログの破棄を行う. */
    private void closeFrameResources() {
        savePreferences();
        if (findReplaceDialog != null) {
            findReplaceDialog.dispose();
        }
    }

    /** エラーメッセージをモーダルダイアログで表示する. */
    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message, APP_TITLE, JOptionPane.ERROR_MESSAGE);
    }
}

/**
 * モードレスの検索・置換ダイアログ.
 *
 * <p>ダイアログを開いたままメインエディタを編集・スクロールできるよう、
 * モーダルフラグを {@code false} に設定しています。1つのダイアログで
 * 「検索」モードと「置換」モードの両方を切り替えて表示します。</p>
 */
class FindReplaceDialog extends JDialog {
    private final NotepadFrame owner;
    private final JTextField searchField = new JTextField(22);
    private final JTextField replaceField = new JTextField(22);
    private final JLabel replaceLabel = new JLabel("置換後の文字列(P):");
    private final JCheckBox matchCaseCheck = new JCheckBox("大文字と小文字を区別する(C)");
    private final JCheckBox wrapAroundCheck = new JCheckBox("周囲に合わせて折り返す(R)", true);
    private final JRadioButton upRadio = new JRadioButton("上へ(U)");
    private final JRadioButton downRadio = new JRadioButton("下へ(D)", true);
    private final JPanel directionPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));

    private final JButton findNextButton = new JButton("次を検索(F)");
    private final JButton replaceButton = new JButton("置換して次に(R)");
    private final JButton replaceAllButton = new JButton("すべて置換(A)");

    FindReplaceDialog(NotepadFrame owner) {
        super(owner, "検索", false);
        this.owner = owner;
        setResizable(false);
        buildUI();
        pack();
        setLocationRelativeTo(owner);
    }

    /** 入力欄・オプション・操作ボタン群のレイアウトとイベントを構築する. */
    private void buildUI() {
        JPanel root = new JPanel(new BorderLayout(10, 8));
        root.setBorder(new EmptyBorder(10, 12, 10, 12));

        JPanel inputsPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 3, 3, 3);
        gbc.anchor = GridBagConstraints.WEST;

        gbc.gridx = 0;
        gbc.gridy = 0;
        inputsPanel.add(new JLabel("検索する文字列(N):"), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        inputsPanel.add(searchField, gbc);

        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        inputsPanel.add(replaceLabel, gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        inputsPanel.add(replaceField, gbc);

        ButtonGroup dirGroup = new ButtonGroup();
        dirGroup.add(upRadio);
        dirGroup.add(downRadio);
        directionPanel.setBorder(BorderFactory.createTitledBorder("方向"));
        directionPanel.add(upRadio);
        directionPanel.add(downRadio);

        JPanel checksPanel = new JPanel(new GridLayout(2, 1, 2, 2));
        checksPanel.add(matchCaseCheck);
        checksPanel.add(wrapAroundCheck);

        JPanel optionsRow = new JPanel(new BorderLayout(8, 0));
        optionsRow.add(checksPanel, BorderLayout.WEST);
        optionsRow.add(directionPanel, BorderLayout.EAST);

        JPanel leftColumn = new JPanel(new BorderLayout(0, 8));
        leftColumn.add(inputsPanel, BorderLayout.NORTH);
        leftColumn.add(optionsRow, BorderLayout.SOUTH);

        JPanel buttonsPanel = new JPanel(new GridLayout(4, 1, 0, 6));
        JButton cancelButton = new JButton("キャンセル");
        buttonsPanel.add(findNextButton);
        buttonsPanel.add(replaceButton);
        buttonsPanel.add(replaceAllButton);
        buttonsPanel.add(cancelButton);

        JPanel rightWrapper = new JPanel(new BorderLayout());
        rightWrapper.add(buttonsPanel, BorderLayout.NORTH);

        root.add(leftColumn, BorderLayout.CENTER);
        root.add(rightWrapper, BorderLayout.EAST);
        setContentPane(root);

        // Enter キーで「次を検索」、Esc キーでダイアログを非表示にする
        getRootPane().setDefaultButton(findNextButton);
        getRootPane().registerKeyboardAction(
                e -> setVisible(false),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW
        );

        findNextButton.addActionListener(e -> {
            // 置換モード時は方向パネルが非表示のため常に下方向へ検索する
            boolean down = directionPanel.isVisible() ? downRadio.isSelected() : true;
            owner.findAndSelect(
                    searchField.getText(),
                    matchCaseCheck.isSelected(),
                    wrapAroundCheck.isSelected(),
                    down,
                    true
            );
        });

        replaceButton.addActionListener(e -> owner.replaceCurrentOrFindNext(
                searchField.getText(),
                replaceField.getText(),
                matchCaseCheck.isSelected(),
                wrapAroundCheck.isSelected()
        ));

        replaceAllButton.addActionListener(e -> {
            String query = searchField.getText();
            int count = owner.replaceAll(query, replaceField.getText(), matchCaseCheck.isSelected());
            if (count == 0) {
                JOptionPane.showMessageDialog(
                        this,
                        "\"" + query + "\" が見つかりません。",
                        "メモ帳",
                        JOptionPane.INFORMATION_MESSAGE
                );
            }
        });

        cancelButton.addActionListener(e -> setVisible(false));
    }

    /** 検索モード／置換モードに応じて不要な入力欄・ボタンの表示を切り替えてリサイズする. */
    void setReplaceMode(boolean replaceMode) {
        setTitle(replaceMode ? "置換" : "検索");
        replaceLabel.setVisible(replaceMode);
        replaceField.setVisible(replaceMode);
        replaceButton.setVisible(replaceMode);
        replaceAllButton.setVisible(replaceMode);
        directionPanel.setVisible(!replaceMode);
        pack();
    }

    /** 検索文字列欄へテキストをセットし、全選択＋フォーカスする. */
    void setSearchText(String text) {
        searchField.setText(text);
        searchField.selectAll();
        searchField.requestFocusInWindow();
    }

    /** 前回の検索オプション状態をダイアログ UI へ反映する. */
    void setSearchOptions(boolean matchCase, boolean wrapAround, boolean down) {
        matchCaseCheck.setSelected(matchCase);
        wrapAroundCheck.setSelected(wrapAround);
        downRadio.setSelected(down);
        upRadio.setSelected(!down);
    }
}

/**
 * 行番号指定ジャンプダイアログ.
 */
class GoToLineDialog extends JDialog {
    /** ユーザーが確定したジャンプ先の行番号（キャンセル時は null）. */
    private Integer targetLine;

    /**
     * 行番号入力用のモーダルダイアログを生成する.
     *
     * @param owner       親ウィンドウ
     * @param currentLine 現在のカーソル行番号（初期表示値）
     * @param maxLine     ドキュメントの総行数（入力範囲の上限）
     */
    GoToLineDialog(Frame owner, int currentLine, int maxLine) {
        super(owner, "指定行へ移動", true);
        setResizable(false);

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(10, 12, 10, 12));

        JLabel prompt = new JLabel("行番号(L) (1 ～ " + maxLine + "):");
        JTextField lineField = new JTextField(String.valueOf(currentLine), 18);
        lineField.selectAll();

        JPanel inputPanel = new JPanel(new BorderLayout(4, 4));
        inputPanel.add(prompt, BorderLayout.NORTH);
        inputPanel.add(lineField, BorderLayout.CENTER);

        JButton okButton = new JButton("移動");
        JButton cancelButton = new JButton("キャンセル");
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(okButton);
        buttons.add(cancelButton);

        root.add(inputPanel, BorderLayout.CENTER);
        root.add(buttons, BorderLayout.SOUTH);
        setContentPane(root);
        getRootPane().setDefaultButton(okButton);

        okButton.addActionListener(e -> {
            try {
                int parsed = Integer.parseInt(lineField.getText().trim());
                if (parsed < 1 || parsed > maxLine) {
                    JOptionPane.showMessageDialog(this, "1 から " + maxLine + " までの行番号を指定してください。", "行へ移動", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                targetLine = parsed;
                dispose();
            } catch (NumberFormatException ex) {
                JOptionPane.showMessageDialog(this, "有効な数値を入力してください。", "行へ移動", JOptionPane.WARNING_MESSAGE);
            }
        });

        cancelButton.addActionListener(e -> dispose());
        getRootPane().registerKeyboardAction(
                e -> dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW
        );

        pack();
        setLocationRelativeTo(owner);
    }

    /** 確定された行番号を返す（キャンセル時は null）. */
    Integer getTargetLine() {
        return targetLine;
    }
}

/**
 * フォント選択ダイアログ.
 *
 * <p>システムにインストール済みのフォント一覧、スタイル（標準/斜体/太字/太字斜体）、
 * およびサイズ（リスト選択または直接数値入力）を選び、リアルタイムプレビュー付きで確定できます。</p>
 */
class FontChooserDialog extends JDialog {
    private static final String[] STYLE_NAMES = {"標準", "斜体", "太字", "太字 斜体"};
    private static final int[] STYLE_VALUES = {Font.PLAIN, Font.ITALIC, Font.BOLD, Font.BOLD | Font.ITALIC};
    private static final Integer[] PRESET_SIZES = {8, 9, 10, 11, 12, 14, 16, 18, 20, 22, 24, 26, 28, 36, 48, 72};

    private final JList<String> familyList;
    private final JList<String> styleList;
    private final JList<Integer> sizeList;
    private final JTextField sizeField;
    private final JLabel sampleLabel;
    /** OK 押下時に確定したフォント（キャンセル時は null）. */
    private Font selectedFont;

    FontChooserDialog(Frame owner, Font initialFont) {
        super(owner, "フォント", true);
        setResizable(false);

        String[] families = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
        familyList = new JList<>(families);
        familyList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        familyList.setSelectedValue(initialFont.getFamily(), true);

        styleList = new JList<>(STYLE_NAMES);
        styleList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        styleList.setSelectedIndex(styleToIndex(initialFont.getStyle()));

        sizeField = new JTextField(String.valueOf(initialFont.getSize()), 6);
        sizeList = new JList<>(PRESET_SIZES);
        sizeList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        sizeList.setSelectedValue(initialFont.getSize(), true);

        sampleLabel = new JLabel("AaBbYyZz あいうえお 123", SwingConstants.CENTER);
        sampleLabel.setPreferredSize(new Dimension(260, 70));
        sampleLabel.setBorder(BorderFactory.createTitledBorder("サンプル"));

        buildUI();
        updateSample();

        pack();
        setLocationRelativeTo(owner);
    }

    /** 3列リスト（フォント名・スタイル・サイズ）とサンプル欄・OK/キャンセルボタンを配置する. */
    private void buildUI() {
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(new EmptyBorder(12, 12, 12, 12));

        JPanel listsPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.fill = GridBagConstraints.BOTH;

        // 左列: フォント名
        gbc.gridx = 0;
        gbc.gridy = 0;
        listsPanel.add(new JLabel("フォント名(F):"), gbc);
        gbc.gridy = 1;
        gbc.weightx = 0.55;
        gbc.weighty = 1.0;
        JScrollPane familyScroll = new JScrollPane(familyList);
        familyScroll.setPreferredSize(new Dimension(210, 180));
        listsPanel.add(familyScroll, gbc);

        // 中列: スタイル
        gbc.gridx = 1;
        gbc.gridy = 0;
        gbc.weightx = 0.25;
        gbc.weighty = 0;
        listsPanel.add(new JLabel("スタイル(Y):"), gbc);
        gbc.gridy = 1;
        gbc.weighty = 1.0;
        JScrollPane styleScroll = new JScrollPane(styleList);
        styleScroll.setPreferredSize(new Dimension(110, 180));
        listsPanel.add(styleScroll, gbc);

        // 右列: サイズ（手入力フィールド + プリセット一覧）
        gbc.gridx = 2;
        gbc.gridy = 0;
        gbc.weightx = 0.20;
        gbc.weighty = 0;
        listsPanel.add(new JLabel("サイズ(S):"), gbc);
        gbc.gridy = 1;
        gbc.weighty = 1.0;
        JPanel sizePanel = new JPanel(new BorderLayout(0, 4));
        sizePanel.add(sizeField, BorderLayout.NORTH);
        JScrollPane sizeScroll = new JScrollPane(sizeList);
        sizeScroll.setPreferredSize(new Dimension(80, 150));
        sizePanel.add(sizeScroll, BorderLayout.CENTER);
        listsPanel.add(sizePanel, gbc);

        JButton okButton = new JButton("OK");
        JButton cancelButton = new JButton("キャンセル");
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(okButton);
        buttons.add(cancelButton);

        JPanel bottomPanel = new JPanel(new BorderLayout(0, 8));
        bottomPanel.add(sampleLabel, BorderLayout.CENTER);
        bottomPanel.add(buttons, BorderLayout.SOUTH);

        root.add(listsPanel, BorderLayout.CENTER);
        root.add(bottomPanel, BorderLayout.SOUTH);
        setContentPane(root);
        getRootPane().setDefaultButton(okButton);

        // 各選択・入力の変更を即座にサンプルプレビューへ反映する
        familyList.addListSelectionListener(e -> updateSample());
        styleList.addListSelectionListener(e -> updateSample());
        sizeList.addListSelectionListener(e -> {
            Integer selected = sizeList.getSelectedValue();
            if (selected != null) {
                sizeField.setText(String.valueOf(selected));
                updateSample();
            }
        });
        sizeField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                updateSample();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                updateSample();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                updateSample();
            }
        });

        okButton.addActionListener(e -> {
            Font f = buildCurrentFont();
            if (f != null) {
                selectedFont = f;
                dispose();
            }
        });
        cancelButton.addActionListener(e -> dispose());
        getRootPane().registerKeyboardAction(
                e -> dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW
        );
    }

    /** 現在の選択・入力値から Font オブジェクトを組み立てる（範囲外・不正値時は null）. */
    private Font buildCurrentFont() {
        String family = familyList.getSelectedValue();
        if (family == null) {
            family = Font.MONOSPACED;
        }
        int styleIdx = Math.max(0, styleList.getSelectedIndex());
        int style = STYLE_VALUES[styleIdx];
        int size;
        try {
            size = Integer.parseInt(sizeField.getText().trim());
            if (size < 6 || size > 120) {
                return null;
            }
        } catch (NumberFormatException ex) {
            return null;
        }
        return new Font(family, style, size);
    }

    /** サンプルラベルのフォントを現在の設定に合わせて更新する. */
    private void updateSample() {
        Font f = buildCurrentFont();
        if (f != null) {
            sampleLabel.setFont(f);
        }
    }

    /** Font スタイル定数 (Font.PLAIN 等) を STYLE_NAMES/STYLE_VALUES のインデックスへ変換する. */
    private static int styleToIndex(int style) {
        for (int i = 0; i < STYLE_VALUES.length; i++) {
            if (STYLE_VALUES[i] == style) {
                return i;
            }
        }
        return 0;
    }

    /** 確定されたフォントを返す（キャンセル時は null）. */
    Font getSelectedFont() {
        return selectedFont;
    }
}
