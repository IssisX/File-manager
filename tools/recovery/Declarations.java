// Use Gradle's bundled Kotlin parser. No resolution, Android SDK or app classpath needed.
import java.nio.file.*;
import java.util.*;
import org.jetbrains.kotlin.cli.jvm.compiler.*;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.psi.*;

class Declarations {
    static void describe(String path, String source, KtDeclaration d, String owner) {
        if (d instanceof KtObjectDeclaration obj && obj.isCompanion()) {
            for (var member : obj.getDeclarations()) describe(path, source, member, "companion");
            return;
        }
        String kind = d instanceof KtNamedFunction ? "fun" :
                      d instanceof KtProperty ? "field" : "type";
        String name = ((KtNamedDeclaration)d).getName();
        var span = d.getTextRange();
        int start = source.codePointCount(0, span.getStartOffset());
        int end = source.codePointCount(0, span.getEndOffset());
        var uses = new TreeSet<String>();
        for (var ref : PsiTreeUtil.findChildrenOfType(d, KtNameReferenceExpression.class)) {
            var parent = ref.getParent();
            if (parent instanceof KtValueArgumentName) continue;
            if (parent instanceof KtCallExpression call && call.getCalleeExpression() == ref)
                parent = call.getParent();
            if (parent instanceof KtQualifiedExpression dot &&
                dot.getSelectorExpression() != null &&
                dot.getSelectorExpression().getTextRange().contains(ref.getTextRange()) &&
                !(dot.getReceiverExpression() instanceof KtThisExpression)) continue;
            uses.add(ref.getReferencedName());
        }
        System.out.printf("%s\t%s\t%s\t%s\t%d\t%d\t%s%n", path, owner, kind, name, start, end, String.join(" ", uses));
    }

    public static void main(String[] args) throws Exception {
        var disposable = Disposer.newDisposable();
        try {
            var env = KotlinCoreEnvironment.createForProduction(disposable,
                    new CompilerConfiguration(), EnvironmentConfigFiles.JVM_CONFIG_FILES);
            var factory = new KtPsiFactory(env.getProject(), false);
            for (String path : args) {
                String source = Files.readString(Path.of(path));
                var file = factory.createFile(Path.of(path).getFileName().toString(), source);
                var error = PsiTreeUtil.findChildOfType(file, PsiErrorElement.class);
                if (error != null) throw new IllegalArgumentException(path + " " + error);
                for (var d : file.getDeclarations()) {
                    if (d instanceof KtClass c && "RecoveryActivity".equals(c.getName())) {
                        for (var member : c.getDeclarations()) describe(path, source, member, "class");
                    } else describe(path, source, d, "file");
                }
            }
        } finally {
            Disposer.dispose(disposable);
        }
    }
}
