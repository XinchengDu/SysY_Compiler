import lexer.LexerAnalyzer;
import lexer.Token;
import lexer.TokenType;
import mips.MipsGenerator;
import parser.*;
import semantic.*;

import static lexer.TokenType.AND;
import static lexer.TokenType.OR;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import ir.IrGenerator;
import ir.IrModule;
import ir.IrOptimizer;

public class Compiler {
    public static void main(String[] args) throws Exception {
        String source = Files.readString(
                Path.of("testfile.txt"),
                StandardCharsets.UTF_8
        );

        List<String> errors = new ArrayList<>();

        // 词法分析
        LexerAnalyzer analyzer = new LexerAnalyzer(source);
        List<Token> tokens = analyzer.analyze();
        collectLexerError(tokens, errors);

        // 语法分析
        Parser parser = new Parser(tokens);
        List<String> output = parser.analyze();
        AstNode root = parser.getRoot();
        collectSyntaxError(root, errors);

        // 语义分析 
        SemanticAnalyzer semanticAnalyzer = new SemanticAnalyzer(root, errors);
        List<Scope> allScopes = semanticAnalyzer.analyeze();
        
        sortErrors(errors);

        try (
                BufferedWriter lexerWriter = Files.newBufferedWriter(
                        Path.of("lexer.txt"), StandardCharsets.UTF_8
                );
                BufferedWriter parserWriter = Files.newBufferedWriter(
                        Path.of("parser.txt"), StandardCharsets.UTF_8
                );
                BufferedWriter symbolWriter = Files.newBufferedWriter(
                        Path.of("symbol.txt"), StandardCharsets.UTF_8
                );
                BufferedWriter errorWriter = Files.newBufferedWriter(
                        Path.of("error.txt"), StandardCharsets.UTF_8
                )
        ) {
            // 词法输出
            for (Token token : tokens) {
                lexerWriter.write(
                        token.getType().name()
                                + " " + token.getContent()
                );
                lexerWriter.newLine();
            }

            // 语法输出
            for (String line : output) {
                parserWriter.write(line);
                parserWriter.newLine();
            }

            // 语义输出
            for (Scope scope : allScopes) {
                for (Symbol symbol : scope.getSymbols()) {
                    if (symbol.getLineNum() == 0) {
                        continue;
                    }

                    symbolWriter.write(
                            scope.getId() + " "
                                    + symbol.getName() + " "
                                    + symbol.getOutputTypeName()
                    );
                    symbolWriter.newLine();
                }
            }

            // 代码生成
            if (errors.isEmpty()) {
                IrGenerator irGenerator = new IrGenerator(root);
                IrModule module = irGenerator.generate();
                generateCode(module, args);
            }

            // 错误输出
            for (String error : errors) {
                errorWriter.write(error);
                errorWriter.newLine();
            }
        }
    }

    private static void generateCode(IrModule module, String[] args) throws Exception {
        boolean optimize = true;
        String prefix = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--no-opt")) {
                optimize = false;
            } else if (args[i].equals("--export") && i + 1 < args.length) {
                prefix = args[++i];
            } else {
                throw new IllegalArgumentException("用法：java Compiler [--no-opt] [--export testfile14学号姓名]");
            }
        }

        // 优化器直接修改 IR，原始文本和未优化汇编要在修改之前取出。
        String before = module.toString();
        Files.writeString(Path.of("llvm_ir_before.txt"), before, StandardCharsets.UTF_8);
        String baseline = null;
        if (!optimize || prefix != null) {
            baseline = new MipsGenerator().generate(module).toString();
        }
        String after = before;
        String optimizedMips = null;
        if (optimize || prefix != null) {
            new IrOptimizer().optimize(module);
            after = module.toString();
            optimizedMips = new MipsGenerator(true).generate(module).toString();
        }
        Files.writeString(Path.of("llvm_ir.txt"), optimize ? after : before, StandardCharsets.UTF_8);
        Files.writeString(Path.of("mips.txt"), optimize ? optimizedMips : baseline, StandardCharsets.UTF_8);

        if (prefix != null) {
            Files.writeString(Path.of(prefix + "_优化前中间代码.txt"), before, StandardCharsets.UTF_8);
            Files.writeString(Path.of(prefix + "_优化后中间代码.txt"), after, StandardCharsets.UTF_8);
            Files.writeString(Path.of(prefix + "_优化前目标代码.txt"), baseline, StandardCharsets.UTF_8);
            Files.writeString(Path.of(prefix + "_优化后目标代码.txt"), optimizedMips, StandardCharsets.UTF_8);
        }
    }

    private static void sortErrors(List<String> errors) {
        errors.sort((first, second) -> {
            int firstLine = Integer.parseInt(first.split(" ")[0]);
            int secondLine = Integer.parseInt(second.split(" ")[0]);
            return Integer.compare(firstLine, secondLine);
        });
    }

    private static void collectLexerError(List<Token> tokens, List<String> errors) {
        for (Token token : tokens) {
            if (token.getType() == TokenType.WRONGOPAND) {
                errors.add(token.getNum() + " a");
                token.setType(AND);
            }

            if (token.getType() == TokenType.WRONGOPOR) {
                errors.add(token.getNum() + " a");
                token.setType(OR);
            }
        }
    }

    private static void collectSyntaxError(AstNode node, List<String> errors) {
        if (node.isIError) {
            errors.add(node.token.getNum() + " i");
        }

        if (node.isJError) {
            errors.add(node.token.getNum() + " j");
        }

        if (node.isKError) {
            errors.add(node.token.getNum() + " k");
        }

        for (AstNode child : node.children) {
            collectSyntaxError(child, errors);
        }
    }

    
}
