package br.com.argos.relatorios;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification;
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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class GeraRelatoriosServidor implements RequestHandler<S3Event, String> {

    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter DATA_BR = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter HORA_BR = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATA_ARQUIVO = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final DateTimeFormatter DATA_CHAVE_ALERTA = DateTimeFormatter.ofPattern("dd-MM-yy");
    private static final DateTimeFormatter DATA_HORA_BR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final DateTimeFormatter DATA_HORA_SQL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Pattern ALERTA_PATTERN = Pattern.compile("\\{([^}]+)}");
    private static final Pattern MAC_PATTERN = Pattern.compile("(?i)^[a-f0-9]{2}(:[a-f0-9]{2}){5}$");
    private static final Pattern NOME_ALERTA_PATTERN = Pattern.compile("^(\\d{2}-\\d{2}-\\d{2})_(.+)\\.csv$", Pattern.CASE_INSENSITIVE);

    private static volatile JasperReport compiledReport;

    private record ServidorCadastrado(
            int id,
            String alias,
            String mac,
            int idUnidade,
            String codigoUnidade,
            String cidadeUnidade
    ) {
    }

    private record RegistroAlerta(
            LocalDateTime dataHora,
            String mac,
            String componente,
            String mensagem
    ) {
    }

    private record ParseLinhaResultado(
            boolean isCabecalho,
            String motivoIgnorado,
            List<RegistroAlerta> registros
    ) {
        static ParseLinhaResultado cabecalho() {
            return new ParseLinhaResultado(true, "", List.of());
        }

        static ParseLinhaResultado ignorada(String motivo) {
            return new ParseLinhaResultado(false, motivo, List.of());
        }

        static ParseLinhaResultado registros(List<RegistroAlerta> registros) {
            return new ParseLinhaResultado(false, "", registros);
        }
    }

    @Override
    public String handleRequest(S3Event event, Context context) {
        if (event == null || event.getRecords() == null || event.getRecords().isEmpty()) {
            log(context, "Evento S3 vazio.");
            return "Nenhum evento S3 para processar.";
        }

        S3EventNotification.S3EventNotificationRecord record = event.getRecords().get(0);
        String bucketEvento = record.getS3().getBucket().getName();
        String key = URLDecoder.decode(record.getS3().getObject().getKey(), StandardCharsets.UTF_8);

        if (!key.startsWith("triggerRelatorio/")) {
            log(context, "Objeto ignorado fora de triggerRelatorio/: " + key);
            return "Ignorado: fora de triggerRelatorio/.";
        }

        String fileName = key.substring(key.lastIndexOf('/') + 1);
        String baseName = removerExtensao(fileName);

        if (baseName.equalsIgnoreCase("geral") || baseName.toLowerCase().startsWith("geral_")) {
            log(context, "Trigger geral ignorado pela Lambda de servidor: " + fileName);
            return "Ignorado: trigger geral.";
        }

        String mac = normalizarMacDoTrigger(baseName);
        if (!MAC_PATTERN.matcher(mac).matches()) {
            log(context, "Nome do trigger nao corresponde a um MAC valido: " + fileName);
            return "MAC invalido no trigger: " + fileName;
        }

        String bucketName = valorOuPadrao(envOpcional("AWS_BUCKET_ALERTS_NAME"), bucketEvento);

        try (S3Client s3 = criarS3Client()) {
            ServidorCadastrado servidor = buscarServidorPorMac(mac);
            if (servidor == null) {
                log(context, "Servidor nao encontrado no banco para o MAC: " + mac);
                return "Servidor nao cadastrado: " + mac;
            }

            S3Object ultimoArquivo = localizarUltimoCsvServidor(s3, bucketName, mac)
                    .orElseThrow(() -> new RuntimeException("Nenhum CSV de alertas encontrado para o MAC " + mac));
            List<RegistroAlerta> alertas = lerAlertasDoCsv(s3, bucketName, ultimoArquivo.key(), mac, context);
            LocalDate dataReferencia = extrairDataDaChave(ultimoArquivo.key()).orElse(LocalDate.now(ZONE));

            gerarRelatorioServidor(s3, bucketName, servidor, alertas, dataReferencia);

            String resumo = String.format(
                    "Relatorio gerado para servidor %s (%s). Alertas processados: %d.",
                    servidor.alias(),
                    servidor.mac(),
                    alertas.size()
            );
            log(context, resumo);
            return resumo;
        }
    }

    private static void gerarRelatorioServidor(
            S3Client s3,
            String bucketName,
            ServidorCadastrado servidor,
            List<RegistroAlerta> alertas,
            LocalDate dataReferencia
    ) {
        String macArquivo = limparNomeArquivo(servidor.mac());
        String nomeArquivo = dataReferencia.format(DATA_ARQUIVO) + "_" + macArquivo + ".pdf";
        String keyDestino = normalizarPrefixo(envOpcional("AWS_RELATORIOS_PREFIX"), "relatorios/") + nomeArquivo;

        gerarEEnviarPdf(
                s3,
                bucketName,
                "Relatorio Diario do Servidor",
                "Servidor: " + servidor.alias() + " (" + servidor.mac() + ") | Unidade: " + servidor.codigoUnidade(),
                alertas,
                dataReferencia,
                keyDestino
        );
    }

    private static Optional<S3Object> localizarUltimoCsvServidor(S3Client s3, String bucketName, String mac) {
        String prefixoAlertas = normalizarPrefixo(envOpcional("AWS_ALERTAS_PREFIX"), "logAlertas/");
        List<S3Object> candidatos = new ArrayList<>();
        String continuationToken = null;

        do {
            ListObjectsV2Request request = ListObjectsV2Request.builder()
                    .bucket(bucketName)
                    .prefix(prefixoAlertas)
                    .continuationToken(continuationToken)
                    .build();

            ListObjectsV2Response response = s3.listObjectsV2(request);
            for (S3Object objeto : response.contents()) {
                String key = objeto.key();
                if (key != null
                        && key.toLowerCase().endsWith(".csv")
                        && normalizarMac(extrairMacDaChave(key).orElse("")).equals(normalizarMac(mac))) {
                    candidatos.add(objeto);
                }
            }

            continuationToken = response.nextContinuationToken();
        } while (continuationToken != null);

        return candidatos.stream().max(Comparator.comparing(S3Object::lastModified));
    }

    private static List<RegistroAlerta> lerAlertasDoCsv(
            S3Client s3,
            String bucketName,
            String key,
            String macFallback,
            Context context
    ) {
        List<RegistroAlerta> registros = new ArrayList<>();

        try (var inputStream = s3.getObject(GetObjectRequest.builder().bucket(bucketName).key(key).build());
             var reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {

            String linha;
            int numeroLinha = 0;

            while ((linha = reader.readLine()) != null) {
                numeroLinha++;
                ParseLinhaResultado resultado = parseLinhaCsvAlertas(linha, macFallback);

                if (resultado.isCabecalho()) {
                    continue;
                }

                if (!resultado.motivoIgnorado().isBlank()) {
                    log(context, "Linha ignorada em " + key + ":" + numeroLinha + " - " + resultado.motivoIgnorado());
                    continue;
                }

                registros.addAll(resultado.registros());
            }
        } catch (Exception e) {
            throw new RuntimeException("Erro lendo CSV de alertas " + key, e);
        }

        return registros;
    }

    private static void gerarEEnviarPdf(
            S3Client s3,
            String bucketName,
            String titulo,
            String escopo,
            List<RegistroAlerta> alertas,
            LocalDate dataReferencia,
            String keyDestino
    ) {
        Path temporario = null;

        try {
            List<Map<String, ?>> linhas = montarLinhasRelatorio(alertas, dataReferencia);
            long total = linhas.size();
            long hardware = contarPorTipo(linhas, "HARDWARE|CPU|RAM|DISCO|REDE|MEMORIA|PROCESSADOR|PROCESSOS");
            long cyber = contarPorTipo(linhas, "MALWARE|DDOS|RANSOMWARE|CYBER|SEGURANCA|INVASAO|ATAQUE");
            String destaque = componenteDestaque(linhas);

            Map<String, Object> parametros = new HashMap<>();
            parametros.put("TITULO", titulo);
            parametros.put("ESCOPO", escopo);
            parametros.put("PERIODO", dataReferencia.format(DATA_BR));
            parametros.put("GERADO_EM", LocalDateTime.now(ZONE).format(DATA_HORA_BR));
            parametros.put("TOTAL", String.valueOf(total));
            parametros.put("HARDWARE", String.valueOf(hardware));
            parametros.put("CYBER", String.valueOf(cyber));
            parametros.put("DESTAQUE", destaque);

            JasperPrint print = JasperFillManager.fillReport(
                    getCompiledReport(),
                    parametros,
                    new JRMapCollectionDataSource(linhas)
            );

            temporario = Files.createTempFile("relatorio-servidor-", ".pdf");
            JasperExportManager.exportReportToPdfFile(print, temporario.toString());

            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucketName)
                            .key(keyDestino)
                            .contentType("application/pdf")
                            .build(),
                    RequestBody.fromFile(temporario)
            );
        } catch (Exception e) {
            throw new RuntimeException("Erro ao gerar ou enviar relatorio para " + keyDestino, e);
        } finally {
            if (temporario != null) {
                try {
                    Files.deleteIfExists(temporario);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static List<Map<String, ?>> montarLinhasRelatorio(List<RegistroAlerta> alertas, LocalDate dataReferencia) {
        List<Map<String, ?>> linhas = new ArrayList<>();

        for (RegistroAlerta alerta : alertas) {
            if (!dataReferencia.equals(alerta.dataHora().toLocalDate())) {
                continue;
            }

            Map<String, Object> item = new HashMap<>();
            item.put("data", alerta.dataHora().toLocalDate().format(DATA_BR));
            item.put("hora", alerta.dataHora().toLocalTime().format(HORA_BR));
            item.put("mac", alerta.mac());
            item.put("componente", alerta.componente());
            item.put("mensagem", alerta.mensagem());
            linhas.add(item);
        }

        linhas.sort(Comparator.comparing(
                linha -> linha.get("data") + " " + linha.get("hora"),
                Comparator.reverseOrder()
        ));

        return linhas;
    }

    private static ParseLinhaResultado parseLinhaCsvAlertas(String linhaCsv, String macDaChave) {
        if (linhaCsv == null || linhaCsv.isBlank()) {
            return ParseLinhaResultado.ignorada("linha vazia");
        }

        String[] partes = linhaCsv.trim().split(";", 3);

        if (partes.length < 3) {
            return ParseLinhaResultado.ignorada("esperado formato Timestamp;MacAdress;MensagensAlerta");
        }

        if (ehCabecalho(partes)) {
            return ParseLinhaResultado.cabecalho();
        }

        LocalDateTime dataHora = parseDataHora(partes[0]);
        if (dataHora == null) {
            return ParseLinhaResultado.ignorada("timestamp invalido: " + partes[0]);
        }

        String mac = MAC_PATTERN.matcher(partes[1].trim()).matches() ? partes[1].trim() : macDaChave;
        if (mac.isBlank()) {
            return ParseLinhaResultado.ignorada("MAC invalido na linha e no nome do arquivo");
        }

        List<RegistroAlerta> registros = new ArrayList<>();
        Matcher matcher = ALERTA_PATTERN.matcher(partes[2]);

        while (matcher.find()) {
            String conteudo = matcher.group(1).trim();
            int separador = conteudo.indexOf(":");
            String componente = separador >= 0
                    ? normalizarTextoComparacao(limparTexto(conteudo.substring(0, separador)))
                    : "GERAL";
            String mensagem = separador >= 0
                    ? limparTexto(conteudo.substring(separador + 1))
                    : limparTexto(conteudo);

            if (!mensagem.isBlank()) {
                registros.add(new RegistroAlerta(dataHora, mac, componente, mensagem));
            }
        }

        return registros.isEmpty()
                ? ParseLinhaResultado.ignorada("nenhuma mensagem de alerta encontrada")
                : ParseLinhaResultado.registros(registros);
    }

    private static boolean ehCabecalho(String[] partes) {
        String primeiraColuna = normalizarTextoComparacao(partes[0]);
        String segundaColuna = normalizarTextoComparacao(partes[1]);
        return primeiraColuna.contains("TIMESTAMP")
                && (segundaColuna.contains("MAC") || segundaColuna.contains("MACADRESS"));
    }

    private static Optional<String> extrairMacDaChave(String chave) {
        String nomeArquivo = chave.substring(chave.lastIndexOf('/') + 1);
        Matcher matcher = NOME_ALERTA_PATTERN.matcher(nomeArquivo);

        if (!matcher.matches()) {
            return Optional.empty();
        }

        String mac = matcher.group(2).replace('_', ':').toLowerCase();
        return MAC_PATTERN.matcher(mac).matches() ? Optional.of(mac) : Optional.empty();
    }

    private static Optional<LocalDate> extrairDataDaChave(String chave) {
        String nomeArquivo = chave.substring(chave.lastIndexOf('/') + 1);
        Matcher matcher = NOME_ALERTA_PATTERN.matcher(nomeArquivo);

        if (!matcher.matches()) {
            return Optional.empty();
        }

        try {
            return Optional.of(LocalDate.parse(matcher.group(1), DATA_CHAVE_ALERTA));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String normalizarMacDoTrigger(String nome) {
        return removerExtensao(nome).replace('_', ':').toLowerCase();
    }

    private static String removerExtensao(String nome) {
        int ponto = nome.lastIndexOf('.');
        return ponto > 0 ? nome.substring(0, ponto) : nome;
    }

    private static ServidorCadastrado buscarServidorPorMac(String mac) {
        List<String> queries = List.of(
                """
                SELECT
                    u.idUnidade AS idUnidade,
                    u.cod_Unidade AS codUnidade,
                    u.cidade,
                    s.id_servidor,
                    s.alias,
                    s.endereco_mac
                FROM unidade u
                JOIN servidor s ON s.fk_unidade = u.idUnidade
                WHERE LOWER(s.endereco_mac) = LOWER(?)
                LIMIT 1;
                """,
                """
                SELECT
                    u.id_unidade AS idUnidade,
                    u.cod_unidade AS codUnidade,
                    u.cidade,
                    s.id_servidor,
                    s.alias,
                    s.endereco_mac
                FROM unidade u
                JOIN servidor s ON s.fk_unidade = u.id_unidade
                WHERE LOWER(s.endereco_mac) = LOWER(?)
                LIMIT 1;
                """
        );

        SQLException ultimoErro = null;

        for (String query : queries) {
            try (Connection conn = DriverManager.getConnection(urlBanco(), env("DB_USER"), env("DB_PASSWORD"));
                 PreparedStatement stmt = conn.prepareStatement(query)) {

                stmt.setString(1, mac);

                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        int idUnidade = rs.getInt("idUnidade");
                        String codigo = valorOuPadrao(rs.getString("codUnidade"), "unidade-" + idUnidade);
                        String cidade = valorOuPadrao(rs.getString("cidade"), "Sem cidade");
                        int idServidor = rs.getInt("id_servidor");

                        return new ServidorCadastrado(
                                idServidor,
                                valorOuPadrao(rs.getString("alias"), "Servidor " + idServidor),
                                rs.getString("endereco_mac"),
                                idUnidade,
                                codigo,
                                cidade
                        );
                    }
                }
            } catch (SQLException e) {
                ultimoErro = e;
            }
        }

        if (ultimoErro != null) {
            throw new RuntimeException("Erro ao buscar servidor no banco", ultimoErro);
        }

        return null;
    }

    private static String urlBanco() {
        String host = env("DB_HOST");
        String database = env("DB_DATABASE");
        String port = valorOuPadrao(envOpcional("DB_PORT"), "3306");

        return "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?serverTimezone=America/Sao_Paulo&characterEncoding=UTF-8&useUnicode=true";
    }

    private static S3Client criarS3Client() {
        String region = env("AWS_REGION");
        String accessKey = envOpcional("AWS_ACCESS_KEY_ID");
        String secretKey = envOpcional("AWS_SECRET_ACCESS_KEY");
        String sessionToken = envOpcional("AWS_SESSION_TOKEN");

        S3ClientBuilder builder = S3Client.builder().region(Region.of(region));

        if (accessKey != null && !accessKey.isBlank() && secretKey != null && !secretKey.isBlank()) {
            AwsCredentials credentials = sessionToken != null && !sessionToken.isBlank()
                    ? AwsSessionCredentials.create(accessKey, secretKey, sessionToken)
                    : AwsBasicCredentials.create(accessKey, secretKey);
            builder.credentialsProvider(StaticCredentialsProvider.create(credentials));
        }

        return builder.build();
    }

    private static JasperReport getCompiledReport() {
        JasperReport report = compiledReport;

        if (report == null) {
            synchronized (GeraRelatoriosServidor.class) {
                report = compiledReport;

                if (report == null) {
                    report = compileReport();
                    compiledReport = report;
                }
            }
        }

        return report;
    }

    private static JasperReport compileReport() {
        try {
            return JasperCompileManager.compileReport(criarDesign());
        } catch (JRException e) {
            throw new RuntimeException("Erro ao compilar template", e);
        }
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

        for (String nome : List.of("TITULO", "ESCOPO", "PERIODO", "GERADO_EM", "TOTAL", "HARDWARE", "CYBER", "DESTAQUE")) {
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

    private static JRDesignStaticText texto(String valor, int x, int y, int largura, int altura, int fonte, boolean negrito) {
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

    private static JRDesignTextField campo(String expressao, int x, int y, int largura, int altura, int fonte, boolean negrito) {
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
            String texto = valor.trim().replaceAll("^\\[", "").replaceAll("]$", "").trim();

            if (texto.matches("^\\d{2}/\\d{2}/\\d{4}.*")) {
                String[] partes = texto.split("\\s+");
                LocalDate data = LocalDate.parse(partes[0], DATA_BR);
                LocalTime hora = partes.length > 1 ? LocalTime.parse(partes[1], HORA_BR) : LocalTime.MIDNIGHT;
                return LocalDateTime.of(data, hora);
            }

            if (texto.matches("^\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}$")) {
                return LocalDateTime.parse(texto, DATA_HORA_SQL);
            }

            return LocalDateTime.parse(texto);
        } catch (Exception e) {
            return null;
        }
    }

    private static long contarPorTipo(List<Map<String, ?>> linhas, String regex) {
        return linhas.stream()
                .filter(linha -> normalizarTextoComparacao(
                        Objects.toString(linha.get("componente"), "")
                                + " "
                                + Objects.toString(linha.get("mensagem"), "")
                ).matches(".*(" + regex + ").*"))
                .count();
    }

    private static String componenteDestaque(List<Map<String, ?>> linhas) {
        Map<String, Long> contagem = new HashMap<>();

        for (Map<String, ?> linha : linhas) {
            String componente = Objects.toString(linha.get("componente"), "GERAL");
            contagem.put(componente, contagem.getOrDefault(componente, 0L) + 1);
        }

        return contagem.entrySet()
                .stream()
                .max(Map.Entry.comparingByValue())
                .map(entry -> entry.getKey() + " (" + entry.getValue() + ")")
                .orElse("Sem alertas");
    }

    private static String env(String nome) {
        String valor = envOpcional(nome);
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("Variavel nao configurada: " + nome);
        }
        return valor;
    }

    private static String envOpcional(String nome) {
        String valor = System.getenv(nome);
        return valor == null ? "" : valor.trim();
    }

    private static String normalizarPrefixo(String valor, String padrao) {
        String prefixo = valorOuPadrao(valor, padrao).trim();
        if (prefixo.isBlank()) {
            prefixo = padrao;
        }
        return prefixo.endsWith("/") ? prefixo : prefixo + "/";
    }

    private static String normalizarMac(String mac) {
        return Objects.toString(mac, "").trim().toLowerCase();
    }

    private static String limparNomeArquivo(String valor) {
        return Objects.toString(valor, "")
                .trim()
                .replace(":", "-")
                .replace("/", "-")
                .replace("\\", "-")
                .replaceAll("[^a-zA-Z0-9._-]", "-");
    }

    private static String limparTexto(String valor) {
        return Objects.toString(valor, "")
                .replaceAll("^\\s*\\[?\\s*", "")
                .replaceAll("\\s*]?\\s*$", "")
                .replaceAll("^['\"]|['\"]$", "")
                .trim();
    }

    private static String normalizarTextoComparacao(String valor) {
        return Normalizer.normalize(Objects.toString(valor, ""), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .trim()
                .toUpperCase();
    }

    private static String valorOuPadrao(String valor, String padrao) {
        return valor == null || valor.isBlank() ? padrao : valor;
    }

    private static void log(Context context, String mensagem) {
        if (context != null) {
            context.getLogger().log(mensagem);
        } else {
            System.out.println(mensagem);
        }
    }
}
