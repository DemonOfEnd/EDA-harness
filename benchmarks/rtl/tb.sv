// Trusted vector driver. Expected values stay outside the simulator.
`timescale 1ns/1ps
module tb;
  reg clk = 0;
  reg reset;
  reg [127:0] stimulus;
  wire [255:0] observed;
  integer f, n, fields;
  top dut(.clk(clk), .reset(reset), .stimulus(stimulus), .observed(observed));
  initial begin
    $dumpfile("trace.vcd");
    $dumpvars(1, tb);
    f = $fopen("stimulus.hex", "r");
    if (f == 0) $fatal(1, "stimulus file unavailable");
    n = 0;
    while (!$feof(f)) begin
      fields = $fscanf(f, "%h %h\n", reset, stimulus);
      if (fields != 2) $fatal(1, "invalid vector");
      #4;
      $display("EH_SAMPLE %0d %064h", n, observed);
      #1 clk = 1;
      #5 clk = 0;
      n = n + 1;
    end
    $fclose(f);
    if (n == 0) $fatal(1, "no stimulus");
    $display("EH_COMPLETE %0d", n);
    $finish;
  end
endmodule
