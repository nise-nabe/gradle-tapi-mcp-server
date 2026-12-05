# 依存 JAR ソースを転置インデックスで引く仕組みと測定

この記事は、gradle-tapi-mcp-server の dependency-sources name locate が、依存ライブラリの `*-sources.jar` を毎回全文検索する代わりに、どのように転置インデックス（inverted index）へ変換して検索しているかを整理したものです。あわせて、手元の VM で測定したインデックス構築時間・ディスクサイズ・検索レイテンシを記録します。

対象バージョンはリポジトリ HEAD の format version 4、測定日は 2026-12-05 です。数値は実装の最適化状況や実行環境によって変わるため、絶対値ではなくオーダーと傾向を読むためのものです。

## 1. 解決したい問題

MCP クライアント側のエージェントは、依存ライブラリ中のクラスや関数を調べるときに、次の 3 ステップを使います。

1. `gradle_index_dependency_sources` で依存ソースを索引化する
2. `gradle_search_dependency_sources` で simple name を検索する
3. `gradle_read_dependency_source` でヒットしたファイルの周辺行を読む

素朴な実装では、検索ごとにすべての sources JAR を開き、`.java` / `.kt` / `.kts` を展開して文字列を走査します。依存ソースが数十 MB ある環境では、1 クエリごとのコストが大きく、MCP の対話的な利用には向きません。

そこで dependency-sources-core は、検索対象を一度だけスキャンして「名前 → 出現位置」の転置インデックスを構築し、検索時は必要な posting list だけをデコードします。

## 2. インデックス構築パイプライン

### 2.1 keep-set の決定

最初に、どのソース集合を索引化するか（keep-set）を決めます。入力は 2 系統あります。

- Idea モデル経由: プロジェクトにアタッチ済みの依存ソース。`projectPath` でサブプロジェクトに絞れる
- 明示指定: `artifacts[]` の GAV、または `sourcePaths[]` のローカル JAR / zip / ディレクトリ

`artifacts[]` に `downloadSources: true` を付けると、不足している `*-sources.jar` を Maven リポジトリから `.gradle/mcp-dependency-sources/jars/` に取得できます。ここで解決した各メンバーは `KeepSetMember(gav, sourceRoot)` として後段に渡されます。

### 2.2 フィンガープリントとキャッシュ

インデックスは `<project>/.gradle/mcp-dependency-sources/<tokenMode>/` に保存されます。再構築が必要かどうかは、`manifest.json` の fingerprint で判定します。

fingerprint の入力は次の通りです。

- index format version
- `tokenMode`（`all` / `idents`）
- keep-set mode（`idea`、`idea:<projectPath>`、`explicit`）
- 各メンバーの GAV
- ソースルートのパス、ファイルサイズ、更新時刻（ディレクトリの場合は配下のソースファイル単位）

重要なのは、JAR 全体の内容ハッシュではなく、サイズと更新時刻を使っている点です。依存 JAR が immutable な Maven artifact である前提では十分に軽量ですが、同じパスへ同サイズ・同更新時刻で内容を差し替えた場合は検知できません。

### 2.3 ソースコーパスの走査

keep-set の各 JAR / zip / ディレクトリから、拡張子が `.java`、`.kt`、`.kts` のエントリだけを UTF-8 テキストとして読み込みます。クラスファイルやリソースは索引対象外です。

### 2.4 字句化と `tokenMode`

テキストは `IdentifierLexer` で識別子らしきトークンに分解されます。トークンには 1 始まりの行番号と列番号が付きます。

`tokenMode` の違いは次の通りです。

| mode | 対象 | 用途 |
|------|------|------|
| `all` | コード識別子に加えて、コメントと文字列中のトークンも索引化 | recall 優先。宣言名以外の語も見つけたい場合 |
| `idents` | コメントと文字列をスキップし、コード中の識別子だけを索引化 | 宣言・参照名だけを高速・小容量で引きたい場合 |

`idents` は単純な行コメントだけでなく、Kotlin の入れ子ブロックコメント、raw string / Java text block、バッククォート識別子、shebang、CRLF も考慮します。

`all` と `idents` は別ディレクトリに保存され、posting の意味が違うため共有されません。検索時の `tokenMode` はインデックス構築時と一致している必要があります。

### 2.5 辞書・文書・posting list

字句化された各出現は、次の 3 つの整数中心の表現に変換されます。

- `dictionary.bin`: simple name を整数 ID に intern する辞書
- `documents.bin`: `(gav, path)` を整数 `docId` に対応づける文書表
- `postings.bin`: 名前 ID ごとの出現位置列（posting list）

これが転置インデックスの核心です。文書ごとに「その文書に何があるか」を持つのではなく、名前ごとに「その名前がどの文書のどこに出るか」を持ちます。

posting の各エントリは論理的には `(docId, line, column)` です。構築時に `docId`、行、列の順へ並ぶため、圧縮しやすい単調増加列になります。

### 2.6 Elias-δ による posting 圧縮

posting list は整数 3 個をそのまま 12 バイトで保存しません。`GapEliasDeltaCodec` が bit stream へ可変長符号化します。

1 件の出現は次の形です。

1. 同一文書かどうかの 1 bit
2. 文書が変わるときだけ、`docId` の差分を Elias-δ で符号化
3. `line + 1` を Elias-δ で符号化
4. `column + 1` を Elias-δ で符号化

先頭の `docId` は `docId + 1`、2 件目以降は前の文書との差分で符号化します。同じファイル内に同じ名前が多数出る場合は doc gap を繰り返さず済み、行番号も小さな整数なら少ない bit で表せます。

`postings.bin` のレイアウトは次の通りです。

```text
u32 name_count
name_count × 12 bytes:
  u32 occurrence_count
  u32 data_offset
  u32 blob_len
concatenated posting blobs
```

オフセット表と blob を分離しているため、検索時には名前 ID に対応する 12 バイトのメタデータを読み、その blob だけをデコードできます。

### 2.7 mmap と検索

インデックス構築直後のサーバプロセス内では、構築済み posting をメモリ上に保持します。一方、ディスクから開いたインデックスでは `postings.bin` を read-only mmap し、posting 全体をヒープへ展開しません。辞書と文書表は検索時に必要なので読み込みますが、posting はクエリされた名前の範囲だけをデコードします。

検索は exact simple-name match です。FQN、prefix、ワイルドカードではありません。

1. クエリ文字列を辞書で引く
2. 辞書になければ posting をデコードせず空を返す
3. あれば posting slice を先頭から必要件数だけデコードする
4. `docId` を `(gav, path)` へ戻し、`LocateHit` を作る

`limit` がある場合、サーバは `limit + 1` 件まで読んで `hitsTruncated` を判定します。つまり通常はデコード量が limit に比例し、コーパス全体のサイズにはほぼ依存しません。`Int.MAX_VALUE` を指定すると無制限になるため、広すぎる語ではデコードとレスポンス生成の両方が大きくなります。

複数クエリの `gradle_search_dependency_sources_multi` は、各 simple name の posting を OR マージし、重複ヒットを除去して `(gav, path, line, column)` でソートします。

### 2.8 本文スニペットはインデックスに入れない

インデックスにはソース本文を保存しません。検索結果の後、`gradle_read_dependency_source` が `source-roots.tsv` の `gav -> sourceRoot` 対応を使って元の JAR / zip / ディレクトリを開き、指定行の周辺だけを UTF-8 スニペットとして返します。

この分離により、インデックスは位置情報だけに小さく保たれ、本文読み取りは必要な 1 ファイルだけで済みます。

## 3. 測定方法

測定には `scripts/measure_dependency_index.py` を使いました。このスクリプトは MCP stdio サーバを起動し、実際の MCP tool call の wall-clock time を測ります。

```bash
./gradlew jar
python3 scripts/measure_dependency_index.py \
  --runs 3 \
  --cold-runs 3 \
  --warm-runs 20 \
  --scan-runs 5 \
  --output build/dependency-index-measurement.json
```

測定対象の依存ソースは次の 4 件です。

| artifact | 主な内容 |
|----------|----------|
| `org.springframework.boot:spring-boot-autoconfigure:3.3.0` | Spring Boot auto-configuration |
| `org.springframework:spring-core:6.1.8` | Spring core |
| `com.google.guava:guava:33.2.1-jre` | Guava |
| `org.jetbrains.kotlin:kotlin-stdlib:2.0.0` | Kotlin standard library |

コーパス全体では、2,566 個のソースファイル、展開後 17,449,916 bytes（16.64 MiB）、JAR 内圧縮後 4,470,254 bytes（4.26 MiB）でした。

実行環境は Linux x86_64、8 logical CPUs、OpenJDK 25.0.5.1 です。sources JAR は事前にダウンロード済みで、表の構築時間にはネットワーク取得時間を含めていません。各時間は MCP JSON-RPC の呼び出しから応答までの wall-clock time です。

比較用の naive scan は、Python で毎回 zip を開き、全ソースを UTF-8 デコードし、simple name を正規表現で数える基準実装です。本番の Java 実装そのものではないため、絶対時間の厳密な比較ではなく「全件走査がクエリごとに数百 ms かかる」ことの目安です。

## 4. 測定結果

### 4.1 インデックス構築とディスクサイズ

| tokenMode | occurrences | unique names | 構築時間 median | cache hit median | index size | 展開ソース比 | postings bytes/occurrence |
|-----------|------------:|-------------:|----------------:|-----------------:|-----------:|-------------:|--------------------------:|
| `all` | 1,965,697 | 44,675 | 1,361 ms | 40 ms | 7.15 MiB | 43.0% | 3.30 |
| `idents` | 843,969 | 27,448 | 1,005 ms | 46 ms | 3.52 MiB | 21.2% | 3.42 |

`cache hit` は再構築せず manifest / fingerprint が一致した場合のインデックス呼び出しです。今回の測定では 40–46 ms だったので、1 秒前後の再構築と比べると 20 倍以上速い一方、単なるクエリよりは重い処理です。これはキャッシュ済みインデックスのロードや side-car ファイル更新を含むためです。

`idents` は `all` と比べて次の効果がありました。

- occurrence 数は 57% 減
- unique name 数は 39% 減
- index size は 51% 減
- 初回構築時間は 26% 短縮

コメントや文字列を除外すると出現数は大きく減りますが、構築時間は出現数ほどには比例しませんでした。zip 展開、UTF-8 デコード、字句化、ファイル I/O など、posting 追加以外の固定コストが残るためです。

### 4.2 検索レイテンシ

検索は `limit: 100` で測定しました。cold first search は、インデックス作成後の新しい MCP サーバプロセスで最初の `AutoConfiguration` 検索を行った時間です。warm search は同じプロセス内での反復中央値です。

| tokenMode | cold first search median |
|-----------|-------------------------:|
| `all` | 232 ms |
| `idents` | 240 ms |

cold では辞書 / 文書表の読み込み、mmap 初期化、JVM / class loading の影響が出ます。`all` と `idents` の差は今回のばらつきより小さく、posting size だけで決まるものではありませんでした。

warm search の中央値は次の通りです。

| query | naive scan median | indexed `all` median | indexed `idents` median |
|-------|------------------:|---------------------:|------------------------:|
| `AutoConfiguration` | 378 ms | 3.7 ms | 4.3 ms |
| `Assert` | 650 ms | 3.3 ms | 3.4 ms |
| `ImmutableList` | 412 ms | 3.0 ms | 3.1 ms |
| `StringUtils` | 375 ms | 3.1 ms | 2.9 ms |
| `NotExistZzz`（存在しない名前） | 371 ms | 0.9 ms | 0.9 ms |

`Assert` の naive scan だけ外れ値気味ですが、他のクエリでも 370–410 ms 前後です。対してインデックス経由の warm search は存在する名前で 3–4 ms、存在しない名前で 0.9 ms でした。MCP transport と JSON シリアライズを含む wall-clock time でも、クエリごとの全文走査に対しておおむね 100 倍級の差が出ています。

存在しない名前がさらに速い理由は、辞書 lookup で終わり、posting blob を 1 bit もデコードしないためです。存在する名前では、`limit: 100` に対応する 101 件までの posting decode、ヒットの sourceRoot 補完、レスポンス生成が入ります。

### 4.3 ディスクサイズの内訳

| file | `all` bytes | `idents` bytes | 役割 |
|------|------------:|---------------:|------|
| `postings.bin` | 6,492,559 | 2,886,770 | 出現位置の圧縮 blob |
| `dictionary.bin` | 724,018 | 522,515 | simple name 辞書 |
| `documents.bin` | 282,271 | 282,271 | GAV とパスの文書表 |
| `manifest.json` | 234 | 236 | format / fingerprint / 統計 |
| `source-roots.tsv` | 787 | 787 | GAV からソースルートへの side-car |

サイズ差の大部分は `postings.bin` です。辞書と文書表も必要ですが、転置インデックスの容量効率を決めているのは posting の可変長符号化です。

## 5. 結果から読み取れること

### インデックス構築は前払いコスト

16.64 MiB のソースに対し、`idents` でも初回構築は約 1 秒かかりました。大きなモノレポや多数の依存を一度に索引化する場合は、`background: true` で投げて `gradle_get_dependency_sources_index_status` を poll するか、`projectPath` / `artifacts[]` で対象を絞るのが適切です。

一方、keep-set が変わらなければ再構築は不要です。依存バージョンを頻繁に変えない通常の開発では、1 回の構築コストを多くの検索で償却できます。

### 検索はコーパスサイズより limit に比例する

転置インデックスの効果により、warm search は 16.64 MiB のコーパスでも数 ms でした。理論上も、辞書 lookup はほぼ定数時間で、posting decode は返す件数に比例します。そのため `limit` を小さく保つことが重要です。

逆に `Int.MAX_VALUE` で無制限にすると、広く使われる名前では大量の posting decode と JSON 化が発生し、インデックスの利点を相殺します。

### `idents` は容量効率が高い

今回のコーパスでは、`idents` は `all` の半分弱のディスクで済みました。クラス名・メソッド名・プロパティ名を引く用途なら、`idents` が十分なことが多いです。コメント中の用語や文字列リテラル中の名前まで探したい場合だけ `all` を選ぶ、という使い分けが妥当です。

### mmap は「全部メモリに載せない」ための仕組み

posting は mmap 参照なので、プロセス再起動後もインデックス全体をヒープへ展開せずに検索できます。ただし、cold first search は 200 ms 台だったため、辞書読み込みや JVM 初期化を含む最初の 1 回は無視できません。長時間動く MCP サーバで反復検索する用途に向いています。

## 6. 注意点と今後の改善余地

- fingerprint は内容ハッシュではなく、パス・サイズ・更新時刻ベースです。同じメタデータで内容だけ差し替える特殊ケースは検知できません。
- exact simple-name match なので、FQN や部分一致の検索はできません。これはインデックス設計を小さく保つための制約でもあります。
- 今回の naive scan は Python 実装であり、Java で最適化した全文検索とは異なります。ただし、クエリごとに全 zip を展開・デコードする計算量自体は変わりません。
- 測定は 3 回の中央値で、VM の OS キャッシュが温まった状態です。ネットワーク取得、冷たいページキャッシュ、より大規模な monorepo では傾向が変わる可能性があります。
- インデックス構築は現状シングルスレッドで順に処理されます。大規模化では JAR 単位の並列字句化や posting merge が改善候補です。
- `cacheHit` でも数十 ms かかっているため、頻繁に index 呼び出しを繰り返すクライアントなら、プロセス内キャッシュをさらに活用する余地があります。

## 7. まとめ

dependency-sources name locate は、依存 JAR のソースを「名前 → 出現位置」の転置インデックスへ変換し、posting を差分 + Elias-δ で圧縮して保存します。本文は保存せず、検索ヒット後に元の sources JAR から必要部分だけを読みます。

測定では、16.64 MiB / 2,566 ファイルの依存ソースに対し、`idents` インデックスは 3.52 MiB、初回構築約 1.0 秒、warm search 約 3 ms でした。初回構築のコストはありますが、クエリごとの全文走査を避けられるため、MCP 経由で繰り返し依存ソースを調べるワークフローに適した設計です。
