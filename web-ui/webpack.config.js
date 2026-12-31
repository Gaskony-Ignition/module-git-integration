const path = require("path");
const webpack = require("webpack");
const ForkTsCheckerWebpackPlugin = require("fork-ts-checker-webpack-plugin");
const ESLintPlugin = require("eslint-webpack-plugin");

module.exports = (webpackConfigEnv, argv) => {
  const { mode = "development" } = argv;

  // Provided by the gateway application — do not bundle these.
  const externals = [
    "react",
    "react-dom",
    "react-router-dom",
    "react-redux",
    // @reduxjs/toolkit is bundled, not taken from the gateway: the page's RTK Query (always
    // bundled, as "@reduxjs/toolkit/query/react" is not an external) must run on the RTK core it
    // was built for. RTK Query 2 imports formatProdErrorMessage, which the gateway's RTK 1.9 lacks.
    // The page keeps its own store, so nothing shares an RTK instance with the gateway.
    "@inductiveautomation/ignition-web-ui",
    "@inductiveautomation/ignition-icons",
    // The platform's resource pages (Resource Definitions panel); see src/gatewayLib.ts.
    "@inductiveautomation/ignition-gateway-lib",
    // Shared with the gateway's ignition-web-ui so <Form> and useForm() use the same instance.
    "react-hook-form",
    "luxon",
  ];

  const envKeys = Object.keys(webpackConfigEnv).reduce((prev, next) => {
    prev[`process.env.${next}`] = JSON.stringify(webpackConfigEnv[next]);
    return prev;
  }, {});

  return {
    mode,
    entry: {
      gitConfig: [path.join(__dirname, "src/index.ts")],
    },
    output: {
      library: "[name]",
      libraryTarget: "umd",
      umdNamedDefine: true,
      filename: "[name].js",
      publicPath: "",
      path: path.resolve(__dirname, "build/generated-resources/mounted/"),
    },
    context: path.resolve(__dirname),
    module: {
      rules: [
        {
          test: /\.css$|.scss$/,
          use: [
            { loader: "style-loader" },
            { loader: "css-loader" },
            { loader: "sass-loader" },
          ],
        },
        {
          test: /\.[tj]sx?$|\.d\.ts$/,
          use: [{ loader: "ts-loader" }, { loader: "babel-loader" }],
          exclude: /node_modules/,
        },
        {
          test: /\.(woff|woff2|eot|ttf|otf)$/i,
          type: "asset/inline",
        },
      ],
    },
    devtool: "source-map",
    plugins: [
      new webpack.DefinePlugin(envKeys),
      new ForkTsCheckerWebpackPlugin(),
      new ESLintPlugin({ files: "./src/**/*.{ts,tsx,js,jsx}" }),
    ],
    resolve: {
      modules: ["node_modules"],
      extensions: [".js", ".jsx", ".scss", ".css", ".ts", ".tsx", ".d.ts"],
    },
    externals,
  };
};
