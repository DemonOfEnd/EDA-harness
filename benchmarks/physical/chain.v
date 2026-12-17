module chain(input A, output Y);
    wire stage0, stage1, stage2;
    EHINV x0(.A(A), .Y(stage0));
    EHINV x1(.A(stage0), .Y(stage1));
    EHINV x2(.A(stage1), .Y(stage2));
    EHINV x3(.A(stage2), .Y(Y));
endmodule
