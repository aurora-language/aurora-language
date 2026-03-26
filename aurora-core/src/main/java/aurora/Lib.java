package aurora;

import java.util.ArrayList;
import java.util.List;

public class Lib {
    public static final List<String> implicitImports = List.of(
            "Aurora.Io"
    );

    public static final List<String> importPaths = new ArrayList<>();

    static {
        String environmentImportPaths = System.getenv("AURPATH");
    }
}
