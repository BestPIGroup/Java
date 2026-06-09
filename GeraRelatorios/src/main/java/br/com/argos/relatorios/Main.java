package br.com.argos.relatorios;

import io.github.cdimascio.dotenv.Dotenv;
import net.sf.jasperreports.engine.JRException;
import net.sf.jasperreports.engine.JasperCompileManager;
import net.sf.jasperreports.engine.JasperExportManager;
import net.sf.jasperreports.engine.JasperFillManager;
import net.sf.jasperreports.engine.JasperPrint;
import net.sf.jasperreports.engine.JasperReport;
import net.sf.jasperreports.engine.data.JRMapCollectionDataSource;
import net.sf.jasperreports.engine.design.JRDesignBand;
import net.sf.jasperreports.engine.design.JRDesignExpression;
import net.sf.jasperreports.engine.design.JRDesignField;
import net.sf.jasperreports.engine.design.JRDesignParameter;
import net.sf.jasperreports.engine.design.JRDesignSection;
import net.sf.jasperreports.engine.design.JRDesignStaticText;
import net.sf.jasperreports.engine.design.JRDesignTextField;
import net.sf.jasperreports.engine.design.JasperDesign;
import net.sf.jasperreports.engine.type.HorizontalTextAlignEnum;
import net.sf.jasperreports.engine.type.TextAdjustEnum;
import net.sf.jasperreports.engine.type.VerticalTextAlignEnum;
import net.sf.jasperreports.engine.type.WhenNoDataTypeEnum;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {

    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");

    private static final DateTimeFormatter DATA_BR = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter HORA_BR = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATA_ARQUIVO = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final DateTimeFormatter DATA_HORA_BR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    private static final Pattern ALERTA_PATTERN = Pattern.compile("\\{([^}]+)}");

    private static final Dotenv DOTENV = Dotenv.configure()
            .directory(".")
            .ignoreIfMissing()
            .load();

    public static void main(String[] args) {
        List<String> macsDaUnidade = List.of(
                "00:11:22:33:44:55",
                "AA:BB:CC:DD:EE:FF"
        );

        gerarRelatorioGeralUnidade("UNIDADE_01", macsDaUnidade, true);

        gerarRelatorioServidor("00:11:22:33:44:55", macsDaUnidade, true);
    }

    public static void gerarRelatorioGeralUnidade(
            String codigoUnidade,
            List<String> macsServidoresDaUnidade,
            boolean agendarFimDoDia
    ) {
        Objects.requireNonNull(codigoUnidade, "codigoUnidade nao pode ser nulo");
        Objects.requireNonNull(macsServidoresDaUnidade, "macsServidoresDaUnidade nao pode ser nulo");

        Runnable tarefa = () -> {
            LocalDate hoje = LocalDate.now(ZONE);

            String nomeArquivo = hoje.format(DATA_ARQUIVO)
                    + "_"
                    + codigoUnidade
                    + "_diario.pdf";

            String keyDestino = "relatorios/" + nomeArquivo;

            Set<String> macsPermitidos = new HashSet<>();

            for (String mac : macsServidoresDaUnidade) {
                if (mac != null && !mac.isBlank()) {
                    macsPermitidos.add(mac.trim().toLowerCase());
                }
            }

            gerarEEnviarPdf(
                    "Relatorio Diario Geral da Unidade",
                    "Unidade: " + codigoUnidade,
                    macsPermitidos,
                    keyDestino
            );

            System.out.println("Relatorio geral enviado para: " + keyDestino);
        };

        tarefa.run();

        if (agendarFimDoDia) {
            agendarTodoDia2358(tarefa);
        }
    }

    public static void gerarRelatorioServidor(
            String macServidor,
            List<String> macsServidoresCadastrados,
            boolean agendarFimDoDia
    ) {
        Objects.requireNonNull(macServidor, "macServidor nao pode ser nulo");

        Runnable gerarServidorClicado = () -> {
            String macArquivo = macServidor
                    .replace(":", "-")
                    .replace("/", "-")
                    .replace("\\", "-");

            String nomeArquivo = LocalDate.now(ZONE).format(DATA_ARQUIVO)
                    + "_"
                    + macArquivo
                    + ".pdf";

            String keyDestino = "relatorios/" + nomeArquivo;

            gerarEEnviarPdf(
                    "Relatorio Diario do Servidor",
                    "Servidor: " + macServidor,
                    Set.of(macServidor.trim().toLowerCase()),
                    keyDestino
            );

            System.out.println("Relatorio do servidor enviado para: " + keyDestino);
        };

        gerarServidorClicado.run();

        if (agendarFimDoDia) {
            Objects.requireNonNull(
                    macsServidoresCadastrados,
                    "macsServidoresCadastrados nao pode ser nulo quando agendarFimDoDia for true"
            );

            agendarTodoDia2358(() -> {
                for (String mac : macsServidoresCadastrados) {
                    if (mac != null && !mac.isBlank()) {
                        gerarRelatorioServidor(mac, macsServidoresCadastrados, false);
                    }
                }
            });
        }
    }

    private static void gerarEEnviarPdf(
            String titulo,
            String escopo,
            Set<String> macsPermitidos,
            String keyDestino
    ) {
        String bucketName = env("AWS_BUCKET_ALERTS_NAME");
        String bucketKey = env("AWS_BUCKET_ALERTS_KEY");

        try (S3Client s3 = criarS3Client()) {
            ResponseBytes<GetObjectResponse> object = s3.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(bucketKey)
                    .build());

            LocalDate hoje = LocalDate.now(ZONE);
            LocalDateTime inicio = hoje.atStartOfDay();
            LocalDateTime fim = hoje.plusDays(1).atStartOfDay();

            List<Map<String, ?>> linhas = new ArrayList<>();

            for (String linhaCsv : object.asUtf8String().lines().toList()) {
                String[] partes = linhaCsv == null ? new String[0] : linhaCsv.trim().split(";", 3);

                if (partes.length < 3) {
                    continue;
                }

                LocalDateTime dataHora = parseDataHora(partes[0]);

                if (dataHora == null) {
                    continue;
                }

                String mac = partes[1].trim();

                if (!macsPermitidos.contains(mac.toLowerCase())) {
                    continue;
                }

                if (dataHora.isBefore(inicio) || !dataHora.isBefore(fim)) {
                    continue;
                }

                Matcher matcher = ALERTA_PATTERN.matcher(partes[2]);

                while (matcher.find()) {
                    String conteudo = matcher.group(1).trim();
                    int separador = conteudo.indexOf(":");

                    String componente = separador >= 0
                            ? conteudo.substring(0, separador).trim().toUpperCase()
                            : "GERAL";

                    String mensagem = separador >= 0
                            ? conteudo.substring(separador + 1).trim()
                            : conteudo;

                    Map<String, Object> item = new HashMap<>();
                    item.put("data", dataHora.toLocalDate().format(DATA_BR));
                    item.put("hora", dataHora.toLocalTime().format(HORA_BR));
                    item.put("mac", mac);
                    item.put("componente", componente);
                    item.put("mensagem", mensagem);

                    linhas.add(item);
                }
            }

            linhas.sort(Comparator.comparing(
                    linha -> linha.get("data") + " " + linha.get("hora"),
                    Comparator.reverseOrder()
            ));

            long total = linhas.size();
            long hardware = contarPorTipo(linhas, "HARDWARE|CPU|RAM|DISCO|REDE|MEMORIA|PROCESSADOR|PROCESSOS");
            long cyber = contarPorTipo(linhas, "MALWARE|DDOS|RANSOMWARE|CYBER|SEGURANCA|INVASAO|ATAQUE");
            String destaque = componenteDestaque(linhas);

            Map<String, Object> parametros = new HashMap<>();
            parametros.put("TITULO", titulo);
            parametros.put("ESCOPO", escopo);
            parametros.put("PERIODO", "Hoje");
            parametros.put("GERADO_EM", LocalDateTime.now(ZONE).format(DATA_HORA_BR));
            parametros.put("TOTAL", String.valueOf(total));
            parametros.put("HARDWARE", String.valueOf(hardware));
            parametros.put("CYBER", String.valueOf(cyber));
            parametros.put("DESTAQUE", destaque);

            JasperReport report = JasperCompileManager.compileReport(criarDesign());

            JasperPrint print = JasperFillManager.fillReport(
                    report,
                    parametros,
                    new JRMapCollectionDataSource(linhas)
            );

            Path temporario = Files.createTempFile("relatorio-argos-", ".pdf");
            JasperExportManager.exportReportToPdfFile(print, temporario.toString());

            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucketName)
                            .key(keyDestino)
                            .contentType("application/pdf")
                            .build(),
                    RequestBody.fromFile(temporario)
            );

            Files.deleteIfExists(temporario);
        } catch (Exception e) {
            throw new RuntimeException("Erro ao gerar ou enviar relatorio", e);
        }
    }

    private static S3Client criarS3Client() {
        String awsRegion = env("AWS_REGION");
        String sessionToken = envOpcional("AWS_SESSION_TOKEN");

        AwsCredentials credentials;

        if (sessionToken != null && !sessionToken.isBlank()) {
            credentials = AwsSessionCredentials.create(
                    env("AWS_ACCESS_KEY_ID"),
                    env("AWS_SECRET_ACCESS_KEY"),
                    sessionToken
            );
        } else {
            credentials = AwsBasicCredentials.create(
                    env("AWS_ACCESS_KEY_ID"),
                    env("AWS_SECRET_ACCESS_KEY")
            );
        }

        return S3Client.builder()
                .region(Region.of(awsRegion))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .build();
    }

    private static JasperDesign criarDesign() throws JRException {
        JasperDesign design = new JasperDesign();

        design.setName("relatorio_argos_alertas");
        design.setPageWidth(595);
        design.setPageHeight(842);
        design.setLeftMargin(35);
        design.setRightMargin(35);
        design.setTopMargin(30);
        design.setBottomMargin(30);
        design.setColumnWidth(525);
        design.setWhenNoDataType(WhenNoDataTypeEnum.ALL_SECTIONS_NO_DETAIL);

        for (String nome : List.of(
                "TITULO",
                "ESCOPO",
                "PERIODO",
                "GERADO_EM",
                "TOTAL",
                "HARDWARE",
                "CYBER",
                "DESTAQUE"
        )) {
            JRDesignParameter parametro = new JRDesignParameter();
            parametro.setName(nome);
            parametro.setValueClass(String.class);
            design.addParameter(parametro);
        }

        for (String nome : List.of("data", "hora", "mac", "componente", "mensagem")) {
            JRDesignField field = new JRDesignField();
            field.setName(nome);
            field.setValueClass(String.class);
            design.addField(field);
        }

        JRDesignBand titulo = new JRDesignBand();
        titulo.setHeight(78);
        titulo.addElement(texto("ARGOS", 0, 0, 525, 16, 12, true));
        titulo.addElement(campo("$P{TITULO}", 0, 22, 525, 24, 18, true));
        titulo.addElement(campo(
                "$P{ESCOPO} + \" | Periodo: \" + $P{PERIODO} + \" | Gerado em: \" + $P{GERADO_EM}",
                0,
                52,
                525,
                16,
                9,
                false
        ));
        design.setTitle(titulo);

        JRDesignBand resumo = new JRDesignBand();
        resumo.setHeight(54);

        resumo.addElement(texto("Total", 0, 6, 120, 14, 9, true));
        resumo.addElement(campo("$P{TOTAL}", 0, 22, 120, 18, 13, true));

        resumo.addElement(texto("Hardware", 135, 6, 120, 14, 9, true));
        resumo.addElement(campo("$P{HARDWARE}", 135, 22, 120, 18, 13, true));

        resumo.addElement(texto("Cyber", 270, 6, 120, 14, 9, true));
        resumo.addElement(campo("$P{CYBER}", 270, 22, 120, 18, 13, true));

        resumo.addElement(texto("Destaque", 405, 6, 120, 14, 9, true));
        resumo.addElement(campo("$P{DESTAQUE}", 405, 22, 120, 18, 11, true));

        design.setPageHeader(resumo);

        JRDesignBand cabecalho = new JRDesignBand();
        cabecalho.setHeight(24);

        String[] headers = {"Data", "Hora", "MAC", "Componente", "Mensagem"};
        int[] xs = {0, 65, 120, 240, 325};
        int[] ws = {65, 55, 120, 85, 200};

        for (int i = 0; i < headers.length; i++) {
            JRDesignStaticText h = texto(headers[i], xs[i], 0, ws[i], 20, 9, true);
            h.setHorizontalTextAlign(HorizontalTextAlignEnum.CENTER);
            cabecalho.addElement(h);
        }

        design.setColumnHeader(cabecalho);

        JRDesignBand detalhe = new JRDesignBand();
        detalhe.setHeight(26);

        String[] fields = {"data", "hora", "mac", "componente", "mensagem"};

        for (int i = 0; i < fields.length; i++) {
            detalhe.addElement(campo(
                    "$F{" + fields[i] + "}",
                    xs[i],
                    2,
                    ws[i],
                    20,
                    8,
                    fields[i].equals("componente")
            ));
        }

        ((JRDesignSection) design.getDetailSection()).addBand(detalhe);

        return design;
    }

    private static JRDesignStaticText texto(
            String valor,
            int x,
            int y,
            int largura,
            int altura,
            int fonte,
            boolean negrito
    ) {
        JRDesignStaticText texto = new JRDesignStaticText();

        texto.setText(valor);
        texto.setX(x);
        texto.setY(y);
        texto.setWidth(largura);
        texto.setHeight(altura);
        texto.setFontSize((float) fonte);
        texto.setBold(negrito);
        texto.setVerticalTextAlign(VerticalTextAlignEnum.MIDDLE);

        return texto;
    }

    private static JRDesignTextField campo(
            String expressao,
            int x,
            int y,
            int largura,
            int altura,
            int fonte,
            boolean negrito
    ) {
        JRDesignTextField campo = new JRDesignTextField();

        campo.setX(x);
        campo.setY(y);
        campo.setWidth(largura);
        campo.setHeight(altura);
        campo.setFontSize((float) fonte);
        campo.setBold(negrito);
        campo.setTextAdjust(TextAdjustEnum.STRETCH_HEIGHT);
        campo.setVerticalTextAlign(VerticalTextAlignEnum.MIDDLE);

        JRDesignExpression expression = new JRDesignExpression();
        expression.setText(expressao);
        campo.setExpression(expression);

        return campo;
    }

    private static LocalDateTime parseDataHora(String valor) {
        try {
            String texto = valor.trim();

            if (texto.matches("^\\d{2}/\\d{2}/\\d{4}.*")) {
                String[] partes = texto.split("\\s+");

                LocalDate data = LocalDate.parse(partes[0], DATA_BR);
                LocalTime hora = partes.length > 1
                        ? LocalTime.parse(partes[1], HORA_BR)
                        : LocalTime.MIDNIGHT;

                return LocalDateTime.of(data, hora);
            }

            return LocalDateTime.parse(texto);
        } catch (Exception e) {
            return null;
        }
    }

    private static long contarPorTipo(List<Map<String, ?>> linhas, String regex) {
        return linhas.stream()
                .filter(linha -> (linha.get("componente") + " " + linha.get("mensagem"))
                        .toUpperCase()
                        .matches(".*(" + regex + ").*"))
                .count();
    }

    private static String componenteDestaque(List<Map<String, ?>> linhas) {
        Map<String, Long> contagem = new HashMap<>();

        for (Map<String, ?> linha : linhas) {
            String componente = String.valueOf(linha.get("componente"));
            contagem.put(componente, contagem.getOrDefault(componente, 0L) + 1);
        }

        return contagem.entrySet()
                .stream()
                .max(Map.Entry.comparingByValue())
                .map(entry -> entry.getKey() + " (" + entry.getValue() + ")")
                .orElse("Sem alertas");
    }

    private static void agendarTodoDia2358(Runnable tarefa) {
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    LocalDateTime agora = LocalDateTime.now(ZONE);
                    LocalDateTime proximaExecucao = agora.toLocalDate().atTime(23, 58);

                    if (!agora.isBefore(proximaExecucao)) {
                        proximaExecucao = proximaExecucao.plusDays(1);
                    }

                    Thread.sleep(Duration.between(agora, proximaExecucao).toMillis());

                    tarefa.run();
                } catch (Exception e) {
                    System.err.println("Erro ao executar tarefa agendada: " + e.getMessage());
                }
            }
        });

        thread.setDaemon(false);
        thread.start();
    }

    private static String env(String nome) {
        String valor = System.getenv(nome);

        if (valor == null || valor.isBlank()) {
            valor = DOTENV.get(nome);
        }

        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("Variavel nao configurada: " + nome);
        }

        return valor;
    }

    private static String envOpcional(String nome) {
        String valor = System.getenv(nome);

        if (valor == null || valor.isBlank()) {
            valor = DOTENV.get(nome);
        }

        return valor;
    }
}