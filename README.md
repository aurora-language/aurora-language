# Aurora Programming Language

AuroraのコンパイラとLanguage Server。Java 21を基盤に開発しています。

## ビルド

Java 21 **JDK**（`javac`を含む）を用意して実行します。

```sh
./gradlew -PskipIntellij :aurora-cli:shadowJar :aurora-lsp:shadowJar
```

`-PskipIntellij` はIntelliJプラグインをビルド対象から外します。省略すると従来どおり含まれます。

## JVM向けコンパイル

```sh
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar compile \
  examples/jvm-basic.ar --target jvm -o build/classes --class-name AuroraMain
java -cp build/classes AuroraMain
```

`120`, `0`, `1`, `2`が順に出力されます。`-o`はクラスファイルの出力ディレクトリです。
省略時は`build/aurora-jvm`、クラス名の既定値は`AuroraMain`です。

JVMバックエンドは共通のパーサ・型推論・型検査を通し、Javaソースを内部生成してJDKのコンパイラAPIでJava 21の`.class`に変換します。生成物の実行にはAurora VMもAuroraのJARも不要です。関数はstaticメソッドになります。トップレベルの文がエントリポイントになるため、`main`関数を使う場合は例のように`main()`を明示的に呼び出します。

初期対応範囲:

- `int`, `long`, `float`, `double`, `bool`, `string`, `void`
- トップレベル関数、引数、再帰呼び出し、return
- 初期値付きトップレベル変数・ローカル変数（`val` / `var`）、四則演算、比較、論理演算、代入
- if / elseif / else、while、repeat-until、ラベルなしbreak / continue
- intの範囲を使うfor-in（`a .. b`、`a ..= b`）。端点は開始時に一度だけ評価し、降順範囲は空になります
- 値を返すif式（各分岐が単一の値式）、算術式や関数引数への埋め込み
- 配列リテラル（空配列・多次元を含む）、添字の読み書き、`.length`、配列のfor-in
- `use Aurora.Io`の`Io::print` / `Io::println`

クラス・レコード・enum、インポート先のトップレベル変数・実行文、nullable型、固定長配列型、ジェネリクス、ラムダ、asyncなどはまだ対応していません。未対応の構文や型はエラーにします。JVMコード生成のエラーは、対応するAuroraのファイル・行・列とソース抜粋で表示します。メッセージの一部はJDKコンパイラ由来です。実行時のスタックトレースをAuroraの行番号に対応させる機能は未対応です。

トップレベルの`val`・`var`は関数から参照できます。初期化とトップレベルの文はソース順に実行され、`val`への再代入とトップレベル宣言名の重複はエラーになります。宣言前の変数を初期化処理から参照する書き方は避けてください。例は[examples/jvm-script.ar](examples/jvm-script.ar)にあります。

配列を使った例は[examples/jvm-arrays.ar](examples/jvm-arrays.ar)を参照してください。要素の型を推定できない空配列は、`val values: int[] = []`のように型を明示するか、型が分かる関数引数・戻り値の位置で使います。

### 複数ファイルの関数

```sh
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar compile \
  examples/modules/src/main.ar --target jvm --project-root examples/modules -o build/modules
java -cp build/modules AuroraMain
```

`42`が出力されます。`--project-root`の既定値は現在のディレクトリです。`use math.Calculate`は、指定ルート内の`aurora/lib/math/Calculate.ar`、`math/Calculate.ar`、`src/math/Calculate.ar`の順に探索します。

インポート先は関数宣言に対応しています。`pub`関数を裸の名前（`answer(20)`）で呼び出せます。`local`関数は同じファイル内の補助関数として使えます。依存先からさらにインポートする構成にも対応し、共通の依存は一度だけ生成します。依存先の関数は自動で再公開しません。

関数の名前解決は各ファイルの宣言と直接のインポートに限られます。同じファイルの関数はインポート関数より優先します。複数のインポートから同名関数が見つかった場合、欠落したモジュール、循環依存はエラーです。import alias・wildcardは未対応です。実行や配布には、出力先の`AuroraMain.class`と`AuroraMain$*.class`をまとめて使用してください。

従来の独自VMも利用できます。`--target`を省略すると`.arobj`を出力します。

```sh
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar run examples/jvm-basic.ar
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar compile examples/jvm-basic.ar -o build/example.arobj
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar run build/example.arobj
```

## Language Server

stdioでエディタに接続します。stdoutはLSPのJSON-RPC専用です。

```sh
java -jar aurora-lsp/build/libs/aurora-lsp.jar
# またはCLI経由
java -jar aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar lsp
```

診断、補完、ホバー、定義ジャンプ、セマンティックトークンを提供します。ドキュメント同期は全文更新（Full）です。

初期化で渡されたワークスペースのルートを使ってインポートを解決します。別ファイルの関数・クラスなどへの定義ジャンプに対応し、開いているモジュールの未保存の内容を解析に使います。編集・クローズ・ファイル変更通知を受けると開いている文書を再解析します。位置情報とハイライトはLSP標準のUTF-16で返します。複数ルートを同時に扱うワークスペースはまだ未対応です。リネームや参照検索などの残課題は[TODO.md](TODO.md)に記載しています。

## 検証

パッケージしたJAR、生成したJVMクラス、stdio上のLSP通信を実際に動かして確認します。

```sh
python3 tests/toolchain_smoke.py -v
```
